# send-command.ps1 -- supervisor-side tool: send a command to the phone's LAN agent.
# Usage: .\send-command.ps1 -PhoneIp <ip> [-Action <action>]
# Actions: update | update_now | status | engine_status | start_engine | stop_engine | restart_engine | signal | ping
# ("update" = supervisor's custom update signal -- the phone runs ONE manifest
#  check on demand; it never polls GitHub on its own.)
param(
    [Parameter(Mandatory = $true)]  [string]$PhoneIp,
    [string]$Action = "status",
    [int]$Port = 18501,
    [string]$SecretFile
)

$ErrorActionPreference = "Stop"
# PS 5.1 quirk: $PSScriptRoot is empty inside param() defaults when the script
# is launched via powershell.exe -File -- resolve it in the body instead.
if (-not $SecretFile) { $SecretFile = Join-Path $PSScriptRoot "agent_secret.txt" }
if (-not (Test-Path $SecretFile)) { throw "Secret file not found: $SecretFile (generate on both ends; never commit it)" }
$secret = (Get-Content $SecretFile -Raw).Trim()

$body = @{ action = $Action } | ConvertTo-Json -Compress
$uri  = "http://${PhoneIp}:${Port}/command"

try {
    $resp = Invoke-RestMethod -Uri $uri -Method Post -Body $body -ContentType "application/json" `
            -Headers @{ "X-Agent-Secret" = $secret } -TimeoutSec 10
    $resp | ConvertTo-Json -Depth 6
} catch {
    Write-Error "Command to $uri failed: $($_.Exception.Message)"
    Write-Host "Hints: phone must be on same Wi-Fi; agent_secret.txt must match the phone's; check port 18501 open on phone."
}