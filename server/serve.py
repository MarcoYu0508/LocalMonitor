#!/usr/bin/env python3
"""LAN viewer for Local Monitor.

Serves the static page and proxies path status, HLS, playback, and WebRTC
signaling from MediaMTX. iPhone Safari turns a typed host and port
into HTTPS on that same port. This process answers both. Media is proxied
on this origin because an HTTPS page cannot call the plain HTTP media ports,
and Safari only creates a WebRTC connection from a secure page.
"""

import hashlib
import json
import os
import re
import socket
import ssl
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer

WEB_ROOT = os.environ.get("LOCAL_MONITOR_WEB", "/opt/local-monitor/web")
PATH_STATUS_URL = "http://127.0.0.1:9997/v3/paths/get/phone"
HLS_ORIGIN = "http://127.0.0.1:8886"
REC_ORIGIN = "http://127.0.0.1:9996"
WEBRTC_ORIGIN = "http://127.0.0.1:8889"
CERT_FILE = os.environ.get("LOCAL_MONITOR_CERT", "/etc/local-monitor/viewer.crt")
KEY_FILE = os.environ.get("LOCAL_MONITOR_KEY", "/etc/local-monitor/viewer.key")
BIND_PORT = 8080
HLS_PREFIX = "/media/hls"
REC_PREFIX = "/media/rec"
WEBRTC_PREFIX = "/media/webrtc"
# Live WebRTC reads the Opus copy. The phone path stays AAC for playback.
WHEP_ROOT = "/live/whep"
WHEP_SESSION_RE = re.compile(
    r"^/live/whep/"
    r"[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-"
    r"[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"
)
MAX_WHEP_BYTES = 256 * 1024
WHEP_RESPONSE_HEADERS = (
    "Content-Type",
    "ETag",
    "Accept-Patch",
    "Accept-Post",
    "ID",
    "Link",
)
PLAYBACK_CACHE = os.environ.get(
    "LOCAL_MONITOR_PLAYBACK_CACHE", "/tmp/local-monitor-playback"
)
PLAYBACK_MAX_SECONDS = 60 * 60
PLAYBACK_MAX_BYTES = 2 * 1024 * 1024 * 1024
PLAYBACK_TTL_SECONDS = 60 * 60
PLAYBACK_WAIT_SECONDS = 15 * 60
PLAYBACK_NAME_RE = re.compile(r"[A-Za-z0-9._-]{1,80}\.mp4\Z")
_PLAYBACK_LOCK = threading.Lock()
_PLAYBACK_JOBS = {}
TLS_CONTEXT = None


def _playback_filename(raw):
    name = (raw or "").strip()
    if PLAYBACK_NAME_RE.fullmatch(name):
        return name
    return "phone.mp4"


def _sweep_playback_cache():
    # Caller holds _PLAYBACK_LOCK. Finished files expire. A download still
    # in progress has no final path yet, so its partial file is left alone
    # until it is older than the same limit.
    now = time.time()
    live = set()
    for key, job in list(_PLAYBACK_JOBS.items()):
        path = job.get("path")
        if not path or not job["event"].is_set():
            continue
        try:
            expired = now - os.path.getmtime(path) > PLAYBACK_TTL_SECONDS
        except OSError:
            expired = True
        if expired:
            try:
                os.remove(path)
            except OSError:
                pass
            del _PLAYBACK_JOBS[key]
        else:
            live.add(path)
    try:
        names = os.listdir(PLAYBACK_CACHE)
    except FileNotFoundError:
        return
    for name in names:
        path = os.path.join(PLAYBACK_CACHE, name)
        if path in live:
            continue
        try:
            if now - os.path.getmtime(path) > PLAYBACK_TTL_SECONDS:
                os.remove(path)
        except OSError:
            continue


def _playback_file(query):
    key = hashlib.sha256(query.encode("utf-8")).hexdigest()
    with _PLAYBACK_LOCK:
        job = _PLAYBACK_JOBS.get(key)
        if job is None:
            job = {"event": threading.Event(), "result": None}
            _PLAYBACK_JOBS[key] = job
            owner = True
            _sweep_playback_cache()
        else:
            owner = False
    if owner:
        try:
            job["result"] = _download_playback(key, query)
            if job["result"]["status"] == 200:
                job["path"] = job["result"]["path"]
        finally:
            job["event"].set()
            if job["result"] is None or job["result"]["status"] != 200:
                with _PLAYBACK_LOCK:
                    if _PLAYBACK_JOBS.get(key) is job:
                        del _PLAYBACK_JOBS[key]
    elif not job["event"].wait(PLAYBACK_WAIT_SECONDS):
        raise urllib.error.URLError("playback preparation timed out")
    result = job["result"]
    if result is None:
        raise urllib.error.URLError("playback preparation failed")
    return result


def _download_playback(key, query):
    request = urllib.request.Request(REC_ORIGIN + "/get?" + query, method="GET")
    opener = urllib.request.build_opener(_NoRedirect)
    try:
        upstream = opener.open(request, timeout=PLAYBACK_WAIT_SECONDS)
    except urllib.error.HTTPError as error:
        body = error.read(65536)
        content_type = error.headers.get("Content-Type", "application/json")
        error.close()
        return {"status": error.code, "ctype": content_type, "body": body}
    os.makedirs(PLAYBACK_CACHE, mode=0o700, exist_ok=True)
    partial = os.path.join(PLAYBACK_CACHE, key + ".part")
    final = os.path.join(PLAYBACK_CACHE, key + ".mp4")
    total = 0
    failure = None
    try:
        with upstream, open(partial, "wb") as output:
            content_type = upstream.headers.get("Content-Type", "video/mp4")
            status = getattr(upstream, "status", None) or upstream.code
            if status != 200 or "json" in content_type:
                body = upstream.read(65536)
                failure = {"status": status, "ctype": content_type, "body": body}
            else:
                while failure is None:
                    chunk = upstream.read(1024 * 1024)
                    if not chunk:
                        break
                    total += len(chunk)
                    if total > PLAYBACK_MAX_BYTES:
                        failure = {
                            "status": 413,
                            "ctype": "application/json",
                            "body": json.dumps(
                                {"error": "playback file is larger than 2 GB"}
                            ).encode("utf-8"),
                        }
                        break
                    output.write(chunk)
        if failure is not None:
            try:
                os.remove(partial)
            except OSError:
                pass
            return failure
        os.replace(partial, final)
    except Exception:
        try:
            os.remove(partial)
        except OSError:
            pass
        raise
    return {"status": 200, "ctype": "video/mp4", "path": final, "size": total}


def _parse_byte_range(header, size):
    if size <= 0:
        return 0, -1
    if header is None:
        return 0, size - 1
    if not header.startswith("bytes=") or "," in header:
        return None
    spec = header[len("bytes="):].strip()
    start_text, separator, end_text = spec.partition("-")
    if separator != "-":
        return None
    try:
        if start_text == "":
            suffix = int(end_text)
            if suffix <= 0:
                return None
            start = max(0, size - suffix)
            end = size - 1
        else:
            start = int(start_text)
            end = int(end_text) if end_text else size - 1
    except ValueError:
        return None
    if start < 0 or start >= size or end < start:
        return None
    return start, min(end, size - 1)


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class ViewerHandler(SimpleHTTPRequestHandler):
    # The HTML response is closed immediately: WebKit will not paint the page
    # while that socket stays open. Media responses stay open. Closing TLS
    # after every segment, without a shutdown alert, makes iPhone refuse
    # later connections to this host.
    protocol_version = "HTTP/1.1"
    timeout = 30

    def __init__(self, *args, **kwargs):
        super().__init__(*args, directory=WEB_ROOT, **kwargs)

    def handle(self):
        try:
            peeked = self.connection.recv(1, socket.MSG_PEEK)
        except (ConnectionResetError, BrokenPipeError, TimeoutError, socket.timeout, OSError):
            return
        if peeked[:1] == b"\x16":
            if not self._accept_tls():
                return
        try:
            super().handle()
        except (ConnectionResetError, BrokenPipeError, TimeoutError, socket.timeout):
            return
        except ssl.SSLError as error:
            print(f"tls failed: {error}", flush=True)
            return

    def finish(self):
        if isinstance(self.connection, ssl.SSLSocket):
            try:
                self.wfile.flush()
            except OSError:
                pass
            try:
                self.connection.unwrap()
            except (OSError, ssl.SSLError):
                pass
        try:
            super().finish()
        except (OSError, ssl.SSLError):
            pass

    def _accept_tls(self):
        if TLS_CONTEXT is None:
            return False
        # setup() already wrapped the raw socket. Drop those buffers before
        # the SSL object takes the same socket, without closing it.
        self.rfile.close()
        self.wfile.close()
        try:
            wrapped = TLS_CONTEXT.wrap_socket(self.connection, server_side=True)
        except ssl.SSLError:
            return False
        self.connection = wrapped
        self.rfile = wrapped.makefile("rb", self.rbufsize)
        self.wfile = wrapped.makefile("wb", self.wbufsize)
        return True

    def end_headers(self):
        path = self.path.split("?", 1)[0]
        if not (
            path.startswith(HLS_PREFIX + "/")
            or path.startswith(REC_PREFIX + "/")
            or path.startswith(WEBRTC_PREFIX + "/")
        ):
            self.send_header("Cache-Control", "no-store")
        if self.close_connection:
            self.send_header("Connection", "close")
        else:
            self.send_header("Connection", "keep-alive")
        super().end_headers()

    def do_GET(self):
        path = self.path.split("?", 1)[0]
        self.close_connection = not (
            path.startswith(HLS_PREFIX + "/") or path.startswith(REC_PREFIX + "/")
        )
        if path == "/api/path":
            self._proxy_path_status()
            return
        if path.startswith(HLS_PREFIX + "/"):
            self._proxy_media(HLS_ORIGIN, HLS_PREFIX)
            return
        if path == REC_PREFIX + "/get":
            self._serve_playback()
            return
        if path.startswith(REC_PREFIX + "/"):
            self._proxy_media(REC_ORIGIN, REC_PREFIX)
            return
        super().do_GET()

    def do_HEAD(self):
        path = self.path.split("?", 1)[0]
        if path == REC_PREFIX + "/get":
            self._serve_playback(include_body=False)
            return
        self.send_error(501)

    def do_POST(self):
        self._dispatch_whep("POST")

    def do_PATCH(self):
        self._dispatch_whep("PATCH")

    def do_DELETE(self):
        self._dispatch_whep("DELETE")

    def do_OPTIONS(self):
        self._dispatch_whep("OPTIONS")

    def _whep_upstream(self):
        path = self.path.split("?", 1)[0]
        if path == WEBRTC_PREFIX + WHEP_ROOT:
            return WHEP_ROOT
        if not path.startswith(WEBRTC_PREFIX + "/"):
            return None
        upstream = path[len(WEBRTC_PREFIX):]
        if WHEP_SESSION_RE.fullmatch(upstream):
            return upstream
        return None

    def _dispatch_whep(self, method):
        # Signaling only. The video itself is UDP on 8189 and does not pass
        # through this process. WHIP publish is not forwarded.
        upstream = self._whep_upstream()
        if upstream is None:
            self.send_error(404)
            return
        session = upstream != WHEP_ROOT
        if session and method not in ("PATCH", "DELETE"):
            self.send_error(405)
            return
        if not session and method not in ("OPTIONS", "POST"):
            self.send_error(405)
            return
        self._proxy_whep(method, upstream)

    def _read_limited_body(self):
        raw = self.headers.get("Content-Length")
        if raw is None:
            return b""
        try:
            length = int(raw)
        except ValueError:
            return None
        if length < 0 or length > MAX_WHEP_BYTES:
            return None
        if length == 0:
            return b""
        body = self.rfile.read(length)
        if len(body) != length:
            return None
        return body

    def _proxy_whep(self, method, upstream):
        body = b""
        if method in ("POST", "PATCH"):
            body = self._read_limited_body()
            if body is None:
                self.send_error(400)
                return
        request = urllib.request.Request(
            WEBRTC_ORIGIN + upstream,
            data=body if method in ("POST", "PATCH") else None,
            method=method,
        )
        if method in ("POST", "PATCH"):
            content_type = self.headers.get("Content-Type")
            if content_type:
                request.add_header("Content-Type", content_type)
        if_match = self.headers.get("If-Match")
        if if_match:
            request.add_header("If-Match", if_match)
        opener = urllib.request.build_opener(_NoRedirect)
        try:
            upstream_response = opener.open(request, timeout=20)
        except urllib.error.HTTPError as error:
            upstream_response = error
        except urllib.error.URLError as error:
            reason = getattr(error, "reason", error)
            payload = json.dumps({"error": str(reason)}).encode("utf-8")
            self.send_response(502)
            self.send_header("Content-Type", "application/json")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)
            return
        try:
            code = getattr(upstream_response, "status", None)
            if code is None:
                code = upstream_response.code
            payload = upstream_response.read(MAX_WHEP_BYTES + 1)
            # 204 must not carry the JSON body gin attaches to an empty success.
            # Headers such as Link still have to pass through: the browser reads
            # ICE servers from the OPTIONS response.
            if code in (204, 205):
                payload = b""
            self.send_response(code)
            for name in WHEP_RESPONSE_HEADERS:
                value = upstream_response.headers.get(name)
                if value:
                    self.send_header(name, value)
            location = upstream_response.headers.get("Location")
            if location:
                self.send_header(
                    "Location", self._rewrite_location(location, WEBRTC_PREFIX)
                )
            if code not in (204, 205):
                self.send_header("Cache-Control", "no-store")
                self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            if payload and code not in (204, 205):
                self.wfile.write(payload)
        finally:
            upstream_response.close()

    def _proxy_path_status(self):
        content_type = "application/json"
        try:
            with urllib.request.urlopen(PATH_STATUS_URL, timeout=3) as response:
                body = response.read()
                code = response.status
                content_type = response.headers.get("Content-Type", content_type)
        except urllib.error.HTTPError as error:
            body = error.read()
            code = error.code
        except urllib.error.URLError as error:
            reason = getattr(error, "reason", error)
            body = json.dumps({"error": str(reason)}).encode("utf-8")
            code = 502
        self.send_response(code)
        self.send_header("Content-Type", content_type)
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _serve_playback(self, include_body=True):
        # MediaMTX fMP4 playback sets the movie duration to 0 and
        # Accept-Ranges: none, so a browser can play the stream but cannot
        # move the playhead. This builds one finite MP4 and serves byte ranges.
        _, _, query = self.path.partition("?")
        params = urllib.parse.parse_qs(query, keep_blank_values=True)
        raw_duration = (params.get("duration") or [""])[0]
        try:
            duration = float(raw_duration)
        except ValueError:
            duration = -1
        if duration <= 0 or duration > PLAYBACK_MAX_SECONDS:
            self._send_bytes(
                400,
                "application/json",
                json.dumps({"error": "playback duration must be 1 second to 60 minutes"}).encode(
                    "utf-8"
                ),
            )
            return
        download = (params.pop("download", ["0"]) or ["0"])[0] == "1"
        raw_name = (params.pop("filename", [""]) or [""])[0]
        disposition = _playback_filename(raw_name) if download else None
        params["format"] = ["mp4"]
        upstream_query = urllib.parse.urlencode(
            [(key, value) for key, values in params.items() for value in values]
        )
        try:
            ready = _playback_file(upstream_query)
        except urllib.error.URLError as error:
            reason = getattr(error, "reason", error)
            self._send_bytes(
                502,
                "application/json",
                json.dumps({"error": str(reason)}).encode("utf-8"),
            )
            return
        except OSError as error:
            self._send_bytes(
                502,
                "application/json",
                json.dumps({"error": str(error)}).encode("utf-8"),
            )
            return
        if ready["status"] != 200:
            self._send_bytes(ready["status"], ready["ctype"], ready["body"])
            return
        self._send_playback_range(
            ready["path"], ready["size"], include_body, disposition
        )

    def _send_bytes(self, status, content_type, body):
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _send_playback_range(self, path, size, include_body, disposition=None):
        self.close_connection = False
        bounds = _parse_byte_range(self.headers.get("Range"), size)
        if bounds is None:
            self.send_response(416)
            self.send_header("Content-Range", "bytes */" + str(size))
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        start, end = bounds
        length = end - start + 1
        partial = self.headers.get("Range") is not None
        self.send_response(206 if partial else 200)
        self.send_header("Content-Type", "video/mp4")
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Cache-Control", "private, max-age=3600")
        if disposition:
            self.send_header(
                "Content-Disposition",
                'attachment; filename="' + disposition + '"',
            )
        if partial:
            self.send_header(
                "Content-Range",
                "bytes " + str(start) + "-" + str(end) + "/" + str(size),
            )
        self.send_header("Content-Length", str(length))
        self.end_headers()
        if not include_body or length == 0:
            return
        with open(path, "rb") as source:
            source.seek(start)
            remaining = length
            while remaining > 0:
                chunk = source.read(min(65536, remaining))
                if not chunk:
                    break
                remaining -= len(chunk)
                try:
                    self.wfile.write(chunk)
                except (BrokenPipeError, ConnectionResetError):
                    self.close_connection = True
                    return

    def _proxy_target(self, prefix):
        raw_path, _, query = self.path.partition("?")
        if not raw_path.startswith(prefix):
            return None
        suffix = raw_path[len(prefix):]
        if not suffix.startswith("/") or suffix.startswith("//") or "\\" in suffix:
            return None
        if query:
            return suffix + "?" + query
        return suffix

    def _rewrite_location(self, location, prefix):
        path = location
        for origin in (HLS_ORIGIN, REC_ORIGIN, WEBRTC_ORIGIN):
            if path.startswith(origin):
                path = path[len(origin):]
                break
        if path.startswith("/") and not path.startswith(prefix + "/"):
            return prefix + path
        return path

    def _rewrite_playlist(self, body, origin, prefix):
        text = body.decode("utf-8", "replace")
        text = text.replace(origin, prefix)
        return text.encode("utf-8")

    def _proxy_media(self, origin, prefix):
        target = self._proxy_target(prefix)
        if target is None:
            self.send_error(400)
            return
        request = urllib.request.Request(origin + target, method="GET")
        cookie = self.headers.get("Cookie")
        if cookie:
            request.add_header("Cookie", cookie)
        range_header = self.headers.get("Range")
        if range_header:
            request.add_header("Range", range_header)
        opener = urllib.request.build_opener(_NoRedirect)
        try:
            upstream = opener.open(request, timeout=60)
        except urllib.error.HTTPError as error:
            upstream = error
        except urllib.error.URLError as error:
            reason = getattr(error, "reason", error)
            body = json.dumps({"error": str(reason)}).encode("utf-8")
            self.send_response(502)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        try:
            code = getattr(upstream, "status", None)
            if code is None:
                code = upstream.code
            headers = upstream.headers
            content_type = headers.get("Content-Type", "")
            playlist = "mpegurl" in content_type or target.split("?", 1)[0].endswith(".m3u8")
            self.send_response(code)
            if content_type:
                self.send_header("Content-Type", content_type)
            cache_control = headers.get("Cache-Control")
            if cache_control:
                self.send_header("Cache-Control", cache_control)
            for name in ("Accept-Ranges", "Content-Range"):
                value = headers.get(name)
                if value:
                    self.send_header(name, value)
            for cookie_value in headers.get_all("Set-Cookie") or []:
                self.send_header("Set-Cookie", cookie_value)
            location = headers.get("Location")
            if location:
                self.send_header("Location", self._rewrite_location(location, prefix))
            if playlist:
                body = self._rewrite_playlist(upstream.read(), origin, prefix)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                return
            # A kept-alive segment with no definite end makes iPhone reload
            # that same file instead of moving to the next one.
            self.close_connection = True
            length = headers.get("Content-Length")
            if length is not None:
                self.send_header("Content-Length", length)
            self.end_headers()
            while True:
                chunk = upstream.read(65536)
                if not chunk:
                    break
                self.wfile.write(chunk)
        finally:
            upstream.close()


class ViewerServer(ThreadingHTTPServer):
    daemon_threads = True
    request_queue_size = 64
    allow_reuse_address = True


class DualStackServer(ViewerServer):
    address_family = socket.AF_INET6

    def server_bind(self):
        self.socket.setsockopt(socket.IPPROTO_IPV6, socket.IPV6_V6ONLY, 0)
        super().server_bind()


def load_tls():
    global TLS_CONTEXT
    if not (os.path.isfile(CERT_FILE) and os.path.isfile(KEY_FILE)):
        print("viewer TLS disabled, certificate missing", flush=True)
        return
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    context.load_cert_chain(CERT_FILE, KEY_FILE)
    TLS_CONTEXT = context
    print(f"viewer TLS certificate {CERT_FILE}", flush=True)


def main():
    load_tls()
    try:
        server = DualStackServer(("::", BIND_PORT), ViewerHandler)
        where = "::"
    except OSError:
        server = ViewerServer(("0.0.0.0", BIND_PORT), ViewerHandler)
        where = "0.0.0.0"
    print(f"local-monitor web on [{where}]:{BIND_PORT} root {WEB_ROOT}", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
