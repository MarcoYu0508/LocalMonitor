#!/usr/bin/env bash
# Install MediaMTX and the viewer onto this Linux host.
# Re-running keeps the existing publisher password.

if [ "$(id -u)" -ne 0 ]; then
  if ! sudo -n true 2>/dev/null; then
    echo "需要免密碼 sudo，或直接用 root 執行這個腳本。" >&2
    exit 1
  fi
  exec sudo -n bash "$0" "$@"
fi

set -euo pipefail

VERSION="v1.22.1"
SRC="$(cd "$(dirname "$0")" && pwd)"
if [ -f "$SRC/.env" ]; then
  set -a
  # shellcheck disable=SC1091
  . "$SRC/.env"
  set +a
fi
: "${LAN_CIDR:?請在 .env 設定 LAN_CIDR，例如 192.0.2.0/24}"
: "${LAN_IP:?請在 .env 設定 LAN_IP}"
LAN_CIDR="${LAN_CIDR//$'\r'/}"
LAN_IP="${LAN_IP//$'\r'/}"
CERT_DNS="${CERT_DNS:-}"
CERT_DNS="${CERT_DNS//$'\r'/}"
if ! printf '%s' "$LAN_CIDR" | grep -Eq '^[0-9]{1,3}(\.[0-9]{1,3}){3}/[0-9]{1,2}$'; then
  echo "LAN_CIDR 不是 IPv4 網段。" >&2
  exit 1
fi
if ! printf '%s' "$LAN_IP" | grep -Eq '^[0-9]{1,3}(\.[0-9]{1,3}){3}$'; then
  echo "LAN_IP 不是 IPv4 位址。" >&2
  exit 1
fi
if [ -n "$CERT_DNS" ] && ! printf '%s' "$CERT_DNS" | grep -Eq '^[A-Za-z0-9.-]+$'; then
  echo "CERT_DNS 只能包含英數、點和減號。" >&2
  exit 1
fi

# Optional. A missing or logged-out Tailscale daemon leaves LAN viewing unchanged.
TS_IP=""
if command -v tailscale >/dev/null 2>&1; then
  TS_IP="$(tailscale ip -4 2>/dev/null | head -n 1 | tr -d '[:space:]' || true)"
fi
if [ -n "$TS_IP" ] && ! printf '%s' "$TS_IP" | grep -Eq '^100\.(6[4-9]|[7-9][0-9]|1[01][0-9]|12[0-7])\.[0-9]{1,3}\.[0-9]{1,3}$'; then
  echo "Tailscale 位址不是 100.64.0.0/10，略過遠端觀看設定。" >&2
  TS_IP=""
fi
WEBRTC_HOSTS="[\"${LAN_IP}\"]"
if [ -n "$TS_IP" ]; then
  WEBRTC_HOSTS="[\"${LAN_IP}\", \"${TS_IP}\"]"
fi

PASS_FILE="/etc/local-monitor/publisher.pass"
CONFIG="/etc/local-monitor/mediamtx.yml"

if ! command -v python3 >/dev/null 2>&1; then
  echo "需要 python3。" >&2
  exit 1
fi
if ! command -v curl >/dev/null 2>&1; then
  echo "需要 curl。" >&2
  exit 1
fi

case "$(uname -m)" in
  x86_64) ARCH="amd64" ;;
  aarch64) ARCH="arm64" ;;
  armv7l) ARCH="armv7" ;;
  armv6l) ARCH="armv6" ;;
  *)
    echo "不支援的 CPU：$(uname -m)" >&2
    exit 1
    ;;
esac

if ! id -u localmonitor >/dev/null 2>&1; then
  NOLOGIN="/usr/sbin/nologin"
  if [ ! -x "$NOLOGIN" ]; then
    NOLOGIN="/bin/false"
  fi
  useradd --system --home-dir /var/lib/local-monitor --shell "$NOLOGIN" localmonitor
fi

install -d -m 755 /etc/local-monitor
install -d -o localmonitor -g localmonitor -m 750 /var/lib/local-monitor
install -d -o localmonitor -g localmonitor -m 750 /var/lib/local-monitor/recordings
install -d -o localmonitor -g localmonitor -m 750 /var/lib/local-monitor/recordings/phone
install -d -m 755 /opt/local-monitor
install -d -m 755 /opt/local-monitor/web

if [ -f "$PASS_FILE" ]; then
  PASS="$(tr -d '[:space:]' < "$PASS_FILE")"
else
  PASS="$(od -An -N8 -tu1 /dev/urandom | awk 'BEGIN { alphabet = "abcdefghijkmnpqrstuvwxyz23456789"; size = length(alphabet) } { for (i = 1; i <= NF; i++) printf "%s", substr(alphabet, ($i % size) + 1, 1) }')"
  umask 077
  printf '%s\n' "$PASS" > "$PASS_FILE"
fi
chown root:root "$PASS_FILE"
chmod 600 "$PASS_FILE"
case "${PASS}${LAN_IP}${LAN_CIDR}${CERT_DNS:-}${TS_IP}${WEBRTC_HOSTS}" in
  *'|'*|*'\'*|*'&'*)
    echo "設定值含有無法代入的字元。" >&2
    exit 1
    ;;
esac

sed -e "s|__PUBLISHER_PASSWORD__|${PASS}|g" \
  -e "s|__LAN_IP__|${LAN_IP}|g" \
  -e "s|__LAN_CIDR__|${LAN_CIDR}|g" \
  -e "s|__WEBRTC_HOSTS__|${WEBRTC_HOSTS}|g" \
  "$SRC/mediamtx.yml" > "$CONFIG"
if grep -Eq '__PUBLISHER_PASSWORD__|__LAN_IP__|__LAN_CIDR__|__WEBRTC_HOSTS__' "$CONFIG"; then
  echo "設定檔裡的密碼或位址沒有被換掉。" >&2
  exit 1
fi
chown root:localmonitor "$CONFIG"
chmod 640 "$CONFIG"

CERT_FILE="/etc/local-monitor/viewer.crt"
KEY_FILE="/etc/local-monitor/viewer.key"
NEED_CERT=0
if [ ! -s "$CERT_FILE" ] || [ ! -s "$KEY_FILE" ]; then
  NEED_CERT=1
elif [ -n "$TS_IP" ]; then
  CERT_SAN="$(openssl x509 -in "$CERT_FILE" -noout -ext subjectAltName 2>/dev/null || true)"
  if ! printf '%s' "$CERT_SAN" | grep -Fq "$TS_IP"; then
    NEED_CERT=1
  fi
fi
if [ "$NEED_CERT" -eq 1 ]; then
  if ! command -v openssl >/dev/null 2>&1; then
    echo "沒有 openssl，iPhone 用 https 開觀看頁會失敗。" >&2
  else
    SAN="IP:${LAN_IP}"
    if [ -n "$TS_IP" ]; then
      SAN="${SAN},IP:${TS_IP}"
    fi
    if [ -n "${CERT_DNS:-}" ]; then
      SAN="${SAN},DNS:${CERT_DNS}"
    fi
    openssl req -x509 -newkey rsa:2048 -sha256 -days 800 -nodes \
      -keyout "$KEY_FILE" -out "$CERT_FILE" \
      -subj "/CN=${LAN_IP}" \
      -addext "subjectAltName=${SAN}"
  fi
fi
if [ -f "$KEY_FILE" ]; then
  chown root:localmonitor "$KEY_FILE" "$CERT_FILE"
  chmod 640 "$KEY_FILE"
  chmod 644 "$CERT_FILE"
fi

install -m 644 "$SRC/web/index.html" /opt/local-monitor/web/index.html
install -m 644 "$SRC/web/reader.js" /opt/local-monitor/web/reader.js
install -m 755 "$SRC/serve.py" /opt/local-monitor/serve.py
install -m 644 "$SRC/systemd/local-monitor-mediamtx.service" /etc/systemd/system/local-monitor-mediamtx.service
install -m 644 "$SRC/systemd/local-monitor-web.service" /etc/systemd/system/local-monitor-web.service

ASSET="mediamtx_${VERSION}_linux_${ARCH}.tar.gz"
BASE="https://github.com/bluenviron/mediamtx/releases/download/${VERSION}"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
curl -fsSL -o "$TMP/$ASSET" "$BASE/$ASSET"
curl -fsSL -o "$TMP/checksums.sha256" "$BASE/checksums.sha256"
(
  cd "$TMP"
  match="$(awk -v asset="$ASSET" '$2 == asset || $2 == ("*" asset) { print }' checksums.sha256)"
  if [ -z "$match" ]; then
    echo "checksums.sha256 裡沒有 ${ASSET}" >&2
    exit 1
  fi
  printf '%s\n' "$match" | sha256sum -c -
)
tar -xzf "$TMP/$ASSET" -C "$TMP" mediamtx
install -m 755 "$TMP/mediamtx" /usr/local/bin/mediamtx

if command -v ufw >/dev/null 2>&1 && ufw status | grep -q "Status: active"; then
  for spec in 8080/tcp 8554/tcp 8886/tcp 8889/tcp 9996/tcp 9997/tcp 8189/udp; do
    port="${spec%/*}"
    proto="${spec#*/}"
    ufw allow from "$LAN_CIDR" to any port "$port" proto "$proto" comment "local-monitor"
  done
fi

if command -v firewall-cmd >/dev/null 2>&1 && firewall-cmd --state >/dev/null 2>&1; then
  for spec in 8080/tcp 8554/tcp 8886/tcp 8889/tcp 9996/tcp 9997/tcp 8189/udp; do
    port="${spec%/*}"
    proto="${spec#*/}"
    firewall-cmd --permanent \
      --add-rich-rule="rule family=\"ipv4\" source address=\"${LAN_CIDR}\" port port=\"${port}\" protocol=\"${proto}\" accept" \
      || true
  done
  firewall-cmd --reload
fi

# Funnel would publish the viewer on the public internet. Keep it off.
if [ -n "$TS_IP" ]; then
  tailscale funnel reset >/dev/null 2>&1 || true
fi

systemctl daemon-reload
systemctl enable local-monitor-mediamtx.service
systemctl enable local-monitor-web.service
systemctl restart local-monitor-mediamtx.service
systemctl restart local-monitor-web.service

ready=0
for _ in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15; do
  if systemctl is-active --quiet local-monitor-mediamtx.service \
    && systemctl is-active --quiet local-monitor-web.service \
    && curl -fsS --max-time 2 -o /dev/null http://127.0.0.1:8080/ 2>/dev/null \
    && curl -fsS --max-time 2 -o /dev/null http://127.0.0.1:9997/v3/paths/get/phone 2>/dev/null; then
    ready=1
    break
  fi
  sleep 1
done
if [ "$ready" -ne 1 ]; then
  echo "服務沒有在時限內起來。" >&2
  systemctl status local-monitor-mediamtx.service --no-pager || true
  systemctl status local-monitor-web.service --no-pager || true
  journalctl -u local-monitor-mediamtx.service -n 40 --no-pager || true
  journalctl -u local-monitor-web.service -n 40 --no-pager || true
  exit 1
fi
PLAYBACK_CODE="$(curl -sS --max-time 5 -o /tmp/local-monitor-playback.txt -w '%{http_code}' \
  'http://127.0.0.1:9996/get?path=phone&start=2000-01-01T00:00:00Z&duration=60&format=fmp4')"
if [ "$PLAYBACK_CODE" != "404" ] && [ "$PLAYBACK_CODE" != "400" ]; then
  echo "回放 API 回了非預期的狀態 ${PLAYBACK_CODE}" >&2
  cat /tmp/local-monitor-playback.txt >&2 || true
  exit 1
fi

echo
echo "Local Monitor 已啟動。"
echo "區網觀看頁：http://${LAN_IP}:8080"
if [ -n "$TS_IP" ]; then
  echo "Tailscale 觀看頁：https://${TS_IP}:8080"
  echo "不要開啟 Tailscale Funnel。"
  echo "請在 Tailscale 管理後台只允許觀看裝置連這台機器的 tcp:8080 與 udp:8189。"
fi
echo "發布帳號：publisher"
echo "發布密碼：${PASS}"
echo "RTSP：rtsp://publisher:${PASS}@${LAN_IP}:8554/phone"
echo "密碼也寫在 ${PASS_FILE}（需 root 才能讀）。"
