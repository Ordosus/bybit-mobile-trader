# adopt-positions.ps1 -- rebuild the phone engine's tracked-position state
# after the 2026-12-24 fresh install wiped trader_state.json while all 5
# positions kept running exchange-side.
#
# Run AFTER the phone has v13 installed and the engine running (this uses
# the new adopt_positions LAN action, which does not exist before v13):
#   powershell.exe -NoProfile -ExecutionPolicy Bypass -File adopt-positions.ps1
#
# Facts source: 2026-12-24 17:35+02 exchange audit (PC pybit) + AGENTS.md.
# ICP targets are derived live from the phone's open orders (its stale
# ladder rungs carry the signal's target prices); all other targets come
# from the audit notes. Only ICP gets resync=true (stale ladder); BTC
# phantoms are left in place per the standing ruling (a resync would
# cancel them).
#
# Pure ASCII (PS 5.1 -File encoding rule).

param(
    [string]$PhoneIp = '192.168.0.101',
    [int]$Port = 18501,
    [string]$SecretFile
)

$ErrorActionPreference = 'Stop'
# PS 5.1 quirk: $PSScriptRoot is empty inside param() defaults when the
# script is launched via powershell.exe -File -- resolve it in the body.
if (-not $SecretFile) { $SecretFile = Join-Path $PSScriptRoot 'agent_secret.txt' }
if (-not (Test-Path $SecretFile)) { throw "Secret file not found: $SecretFile" }
$secret = (Get-Content $SecretFile -Raw).Trim()

function Send-AgentCommand([string]$JsonBody) {
    $uri = "http://${PhoneIp}:${Port}/command"
    return Invoke-RestMethod -Uri $uri -Method Post -Headers @{ 'X-Agent-Secret' = $secret } `
        -Body $JsonBody -ContentType 'application/json' -TimeoutSec 30
}

# --- 0. reachability + version gate (adopt_positions exists from v13) -----
$ver = Send-AgentCommand '{"action":"app_version"}'
if (-not $ver.ok) { throw "phone did not answer: $($ver.error)" }
$app = $ver
if ($null -ne $ver.app) { $app = $ver.app }
$code = [int]$app.version_code
if ($code -lt 13) { throw "phone is on versionCode $code -- install v13 first (adopt_positions does not exist before it)" }
Write-Host "phone v$($app.version_name) (code $code) update-state: $($app.state)"

# --- 1. sanity: engine state + exchange positions -------------------------
$st = Send-AgentCommand '{"action":"engine_status"}'
if (-not $st.ok) { throw "engine_status failed: $($st.error)" }
Write-Host "engine running: $($st.engine.running)  exchange positions: $($st.positions.Count)"

# --- 2. derive ICP targets from its open ladder ----------------------------
# ICP is SHORT: the TP rungs are Buy Limits below the entry price (1.4445).
$icpTargets = @()
$ord = Send-AgentCommand '{"action":"orders","symbol":"ICPUSDT"}'
if ($ord.ok) {
    foreach ($o in $ord.orders) {
        if ($o.side -eq 'Buy' -and $o.order_type -eq 'Limit' -and [double]$o.price -lt 1.4445 -and "$($o.status)" -notmatch 'Filled|Cancelled') {
            $icpTargets += [double]$o.price
        }
    }
}
$icpTargets = @($icpTargets | Sort-Object -Descending)
if ($icpTargets.Count -eq 0) {
    Write-Host "WARNING: no ICP target orders found -- ICP will adopt without targets (no BE arm, no resync)"
} else {
    Write-Host "ICP targets from exchange: $($icpTargets -join ', ')"
}

# --- 3. build the adoption payload (facts from the 17:35+02 audit) --------
$positions = @(
    @{ symbol = 'ARKMUSDT';  side = 'LONG';  qty = 309;    init_qty = 309;    avg_px = 0.06084;    be_done = $true;  dca_done = $true;  dca_px = 0.0588;  targets = @(0.06141, 0.063483, 0.065879, 0.068873); stop = 0.05651; msg_id = 20690; resync = $false }
    @{ symbol = 'LINEAUSDT'; side = 'SHORT'; qty = -12040; init_qty = 12040;  avg_px = 0.00162732; be_done = $false; dca_done = $true;  dca_px = 0.001715; targets = @(0.001585, 0.001517, 0.001436, 0.001312); stop = 0.001838; msg_id = 0;     resync = $false }
    @{ symbol = 'ORDIUSDT';  side = 'SHORT'; qty = -8.98;  init_qty = 8.98;   avg_px = 2.17598441; be_done = $false; dca_done = $true;  dca_px = 2.2486;  targets = @(2.091, 1.999, 1.889, 1.747);            stop = 2.39;    msg_id = 0;     resync = $false }
    @{ symbol = 'ICPUSDT';   side = 'SHORT'; qty = -7;     init_qty = 3.5;    avg_px = 1.4445;     be_done = $false; dca_done = $true;  dca_px = 1.4591;  targets = $icpTargets;                                      stop = 1.533;   msg_id = 20680; resync = $true }
    @{ symbol = 'BTCUSDT';   side = 'LONG';  qty = 0.001;  init_qty = 0.001;  avg_px = 45025.7;    be_done = $true;  dca_done = $false; dca_px = 44000;   targets = @(45858, 47164, 48116, 50381);                stop = 42100;  msg_id = 20646; resync = $false }
)
# All DCA adds are gone (filled or cancelled) -> empty order id.
foreach ($p in $positions) { $p | Add-Member -NotePropertyName dca_order_id -NotePropertyValue '' -Force }

$body = @{ action = 'adopt_positions'; positions = $positions } | ConvertTo-Json -Depth 8 -Compress
Write-Host "sending adopt_positions ($($positions.Count) records)..."
$resp = Send-AgentCommand $body
Write-Host ($resp | ConvertTo-Json -Depth 8)
if (-not $resp.ok) { throw "adoption failed: $($resp.error)" }

# --- 4. verify: tracked positions back on the phone ------------------------
$diag = Send-AgentCommand '{"action":"engine_diag"}'
Write-Host ($diag | ConvertTo-Json -Depth 8)