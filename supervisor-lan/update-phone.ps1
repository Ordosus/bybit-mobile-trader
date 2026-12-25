# RETIRED 2026-12-25 (user decision): the phone app no longer has in-app
# update machinery (GitHub checks removed); installs are manual via ADB.
# Do not run this script -- kept only for reference/history.
#
# update-phone.ps1 -- drive a phone update end-to-end from the PC (phone v11+).
#
# Flow:
#   1. send the LAN "update" signal (phone checks the manifest, downloads the
#      APK with a progress notification on the phone);
#   2. poll the LAN "app_version" action (v11+) every 10 s: update state,
#      download percent, pending version, installed versionCode, last error;
#   3. announce when the download is READY -- the user must tap the install
#      notification (Android cannot self-install; that one tap is the only
#      manual part of the whole process);
#   4. keep polling until the installed versionCode reaches the pending (or
#      -TargetVersion) version, or the phone reports an error, or timeout.
#
# Pure ASCII (PS 5.1 -File encoding rule). Requires the phone to run v11+
# (the app_version action does not exist in older builds; on older phones
# every poll logs "no app object" until timeout).
#
# Usage:
#   powershell.exe -NoProfile -ExecutionPolicy Bypass -File update-phone.ps1
#     [-PhoneIp 192.168.0.101] [-Port 18501] [-TargetVersion 12]
#     [-TimeoutMinutes 25] [-SecretFile <path>]
param(
    [string]$PhoneIp = '192.168.0.101',
    [int]$Port = 18501,
    [int]$TargetVersion = 0,
    [int]$TimeoutMinutes = 25,
    [string]$SecretFile = (Join-Path $PSScriptRoot 'agent_secret.txt')
)

$ErrorActionPreference = 'Stop'
if (-not (Test-Path $SecretFile)) { throw "agent secret file not found: $SecretFile" }
$secret = (Get-Content $SecretFile -Raw).Trim()

function Send-AgentCommand([string]$JsonBody) {
    $headers = @{ 'X-Agent-Secret' = $secret }
    $uri = "http://${PhoneIp}:${Port}/command"
    return Invoke-RestMethod -Uri $uri -Method Post -Headers $headers -Body $JsonBody -ContentType 'application/json' -TimeoutSec 10
}

# 1. trigger the update check on the phone
$ack = Send-AgentCommand '{"action":"update"}'
Write-Host ("update signal ack: ok={0}" -f $ack.ok)

# 2..4. poll until ready / installed / error / timeout
$deadline = (Get-Date).AddMinutes($TimeoutMinutes)
$announcedReady = $false
while ((Get-Date) -lt $deadline) {
    Start-Sleep -Seconds 10
    $resp = Send-AgentCommand '{"action":"app_version"}'
    $app = $resp.app
    if ($null -eq $app) {
        Write-Host "app_version returned no app object (phone older than v11?) -- retrying"
        continue
    }
    $installed = [int]$app.version_code
    $pending = [int]$app.pending_version
    $pct = [int]$app.download_percent
    $state = $app.state
    $err = $app.last_error
    $ts = Get-Date -Format 'HH:mm:ss'
    Write-Host ("[$ts] installed=v$installed pending=v$pending state=$state pct=$pct% err='$err'")
    if ($state -eq 'error') {
        Write-Host "UPDATE ERROR: $err"
        break
    }
    if ($state -eq 'ready' -and -not $announcedReady) {
        Write-Host ">>> DOWNLOAD COMPLETE -- USER: tap the install notification NOW <<<"
        $announcedReady = $true
    }
    $done = $false
    if ($TargetVersion -gt 0 -and $installed -ge $TargetVersion) { $done = $true }
    elseif ($pending -gt 0 -and $installed -ge $pending) { $done = $true }
    if ($done) {
        Write-Host "SUCCESS: installed v$installed (target/pending reached) -- update complete"
        break
    }
}
if ((Get-Date) -ge $deadline) {
    Write-Host "TIMEOUT: update did not complete within $TimeoutMinutes minutes -- check the phone"
}