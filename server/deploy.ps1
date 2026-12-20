# Full install from this PC. Copies this folder to the host and runs install.sh there.
# MediaMTX restarts, so the camera stream drops until the phone reconnects.
# The SSH target comes from .env (DEPLOY_TARGET). -Target overrides it.
# Usage, from this directory:
#   .\deploy.ps1
#   .\deploy.ps1 -Target user@192.0.2.10

param(
    [string]$Target = ""
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $MyInvocation.MyCommand.Path
$Remote = "/tmp/local-monitor-src"

. (Join-Path $Root "dotenv.ps1")
Import-LocalMonitorEnv (Join-Path $Root ".env")
if ([string]::IsNullOrWhiteSpace($Target)) {
    $Target = $env:DEPLOY_TARGET
}
if ([string]::IsNullOrWhiteSpace($Target)) {
    throw "請在 .env 設定 DEPLOY_TARGET，或傳入 -Target。"
}

ssh -o BatchMode=yes $Target "rm -rf $Remote"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

# The destination must not already exist, so scp names the uploaded folder $Remote
# instead of nesting another copy inside it. .env travels with the folder so
# install.sh can read LAN_CIDR and LAN_IP; it is not part of the git tree.
scp -o BatchMode=yes -r $Root "${Target}:${Remote}"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

ssh -o BatchMode=yes $Target "bash $Remote/install.sh"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
