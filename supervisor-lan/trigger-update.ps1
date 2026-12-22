# trigger-update.ps1 — on-demand update: bump the manifest version in the local
# repo clone, push to GitHub, then tell the phone agent to check immediately.
#
# Prereqs: git remote "origin" configured (GitHub), agent_secret.txt present,
# and the phone reachable at -PhoneIp on the LAN.
param(
    [Parameter(Mandatory = $true)] [string]$PhoneIp,
    [string]$RepoDir = (Join-Path $PSScriptRoot ".."),
    [string]$SendCmd = (Join-Path $PSScriptRoot "send-command.ps1")
)

$ErrorActionPreference = "Stop"
$manifestPath = Join-Path $RepoDir "update\manifest.json"
$m = Get-Content $manifestPath -Raw | ConvertFrom-Json
$m.version = $m.version + 1
$m.updated = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
$m | ConvertTo-Json -Depth 10 | Set-Content $manifestPath -Encoding UTF8

Push-Location $RepoDir
git add update/manifest.json
git -c user.name="Supervisor" -c user.email="supervisor@local" commit -m "release: bump manifest to v$($m.version)"
git push origin main
Pop-Location

Write-Host "Manifest bumped to v$($m.version) and pushed. Triggering phone agent..."
& $SendCmd -PhoneIp $PhoneIp -Action update_now