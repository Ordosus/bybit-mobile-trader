# RETIRED 2026-12-25 (user decision): the phone app no longer has in-app
# update machinery (GitHub checks removed); installs are manual via ADB.
# Do not run this script -- kept only for reference/history.
#
# trigger-update.ps1 -- supervisor-driven release pipeline.
# User decision 2026-12-23: updates originate from the PC; the phone NEVER
# polls GitHub on its own -- it waits for this script's "update" signal.
#
# What it does, end to end:
#   1. Bump update/manifest.json version (+ timestamp, clear stale sha256),
#      commit, push to main.
#   2. Wait for the "Build Android APK" CI run on that commit to finish
#      (the workflow builds the APK, publishes release v<version>, and
#      auto-commits the manifest sha256 with [skip ci]).
#   3. Send the phone's LAN agent the custom "update" signal -- the phone
#      then runs ONE manifest check, downloads the new APK, verifies
#      SHA-256, and shows a "tap to install" notification (Android always
#      requires one user tap; it cannot self-install).
#
# Prereqs: git remote "origin" configured (GitHub), agent_secret.txt present
# in this folder, phone reachable at -PhoneIp on the LAN Wi-Fi.
# Optional: $env:GH_TOKEN or github_token.txt next to this script for the
# CI-wait polling (avoids GitHub's anonymous rate limit).
param(
    [Parameter(Mandatory = $true)] [string]$PhoneIp,
    [string]$RepoDir,
    [string]$SendCmd,
    [int]$CiTimeoutMinutes = 25
)

$ErrorActionPreference = "Stop"
# PS 5.1 quirk: $PSScriptRoot is empty inside param() defaults when the script
# is launched via powershell.exe -File -- resolve it in the body instead.
if (-not $RepoDir) { $RepoDir = Join-Path $PSScriptRoot ".." }
if (-not $SendCmd) { $SendCmd = Join-Path $PSScriptRoot "send-command.ps1" }
$repo = "Ordosus/bybit-mobile-trader"

# --- GitHub token (optional; used only for CI-wait polling) ---
$token = $null
if ($env:GH_TOKEN) { $token = $env:GH_TOKEN }
elseif (Test-Path (Join-Path $PSScriptRoot "github_token.txt")) {
    $token = (Get-Content (Join-Path $PSScriptRoot "github_token.txt") -Raw).Trim()
}
$apiHeaders = @{ Accept = "application/vnd.github+json" }
if ($token) { $apiHeaders["Authorization"] = "token $token" }

# --- 1) bump manifest + push ---
$manifestPath = Join-Path $RepoDir "update\manifest.json"
$m = Get-Content $manifestPath -Raw | ConvertFrom-Json
$m.version = $m.version + 1
$m.updated = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
# CI fills the sha256 for the new version itself; clear the stale one so a
# phone check mid-build never verifies against the previous build's hash.
$m.components.android_app.sha256 = ""
# Bump the COMPONENT version too: CI tags the release from
# components.android_app.version, and the phone's UpdateManager compares the
# same field against its installed version. Bumping only the top-level
# "version" left CI re-publishing under the old tag and the phone never
# seeing an update (bug hit on the v6 bump, 2026-12-23).
$m.components.android_app.version = $m.components.android_app.version + 1
# Write WITHOUT BOM: the phone's org.json parser rejects a leading BOM.
# (PS 5.1 `Set-Content -Encoding UTF8` adds one -- hence WriteAllText.)
$json = ($m | ConvertTo-Json -Depth 10) + "`n"
[IO.File]::WriteAllText($manifestPath, $json)

Push-Location $RepoDir
git add update/manifest.json
git -c user.name="Supervisor" -c user.email="supervisor@local" commit -m "release: bump manifest to v$($m.version)"
git push origin main
$headSha = (git rev-parse HEAD).Trim()
Pop-Location

Write-Host "Manifest bumped to v$($m.version) and pushed (commit $($headSha.Substring(0,7)))."
Write-Host "Waiting for CI (build + release + sha256 auto-fill)..."

# --- 2) wait for the CI run on this commit ---
$deadline = (Get-Date).AddMinutes($CiTimeoutMinutes)
$green = $false
while ((Get-Date) -lt $deadline) {
    Start-Sleep -Seconds 45
    try {
        $runs = Invoke-RestMethod -Uri "https://api.github.com/repos/$repo/actions/runs?per_page=10" `
            -Headers $apiHeaders -ErrorAction Stop
    } catch {
        Write-Host "  (status check failed: $($_.Exception.Message))"
        continue
    }
    $run = $runs.workflow_runs | Where-Object { $_.head_sha -eq $headSha } | Select-Object -First 1
    if (-not $run) { Write-Host "  no run yet for $($headSha.Substring(0,7))..."; continue }
    if ($run.status -eq "completed") {
        if ($run.conclusion -eq "success") { $green = $true; break }
        throw "CI run failed (conclusion: $($run.conclusion)) -- fix before signaling the phone."
    }
    Write-Host "  run #$($run.run_number): $($run.status) ..."
}
if (-not $green) { throw "Timed out after $CiTimeoutMinutes min waiting for CI." }

# --- 3) supervisor update signal to the phone ---
Write-Host "CI green -- release v$($m.version) published with manifest sha256 filled."
Write-Host "Sending 'update' signal to the phone..."
& $SendCmd -PhoneIp $PhoneIp -Action update

Write-Host "Done. On the phone a 'tap to install' notification appears -- one tap installs it."