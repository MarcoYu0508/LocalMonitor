# Update the viewer on the Linux host. MediaMTX keeps running, so the camera stream stays up.
# The SSH target comes from .env (DEPLOY_TARGET). -Target overrides it.
# Usage, from this directory:
#   .\deploy-web.ps1
#   .\deploy-web.ps1 -Target user@192.0.2.10

param(
    [string]$Target = ""
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $MyInvocation.MyCommand.Path

. (Join-Path $Root "dotenv.ps1")
Import-LocalMonitorEnv (Join-Path $Root ".env")
if ([string]::IsNullOrWhiteSpace($Target)) {
    $Target = $env:DEPLOY_TARGET
}
if ([string]::IsNullOrWhiteSpace($Target)) {
    throw "請在 .env 設定 DEPLOY_TARGET，或傳入 -Target。"
}

scp -o BatchMode=yes `
    (Join-Path $Root "web\index.html") `
    (Join-Path $Root "web\reader.js") `
    (Join-Path $Root "serve.py") `
    "${Target}:/tmp/"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

ssh -o BatchMode=yes $Target @'
python3 -m py_compile /tmp/serve.py &&
sudo -n install -m 644 /tmp/index.html /opt/local-monitor/web/index.html &&
sudo -n install -m 644 /tmp/reader.js /opt/local-monitor/web/reader.js &&
sudo -n install -m 755 /tmp/serve.py /opt/local-monitor/serve.py &&
sudo -n systemctl restart local-monitor-web.service &&
sleep 1 &&
systemctl is-active local-monitor-web.service &&
curl -fsS -o /dev/null -w "page %{http_code}\n" http://127.0.0.1:8080/
'@
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$viewerHost = ($Target -split "@")[-1]
Write-Host "觀看頁已更新：http://${viewerHost}:8080"
