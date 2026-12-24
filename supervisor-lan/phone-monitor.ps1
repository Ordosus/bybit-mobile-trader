# phone-monitor.ps1 -- 30-minute phone trader monitor.
#
# REPLACES the old "Strata background job sleeps 30 min" report cycle: the PC
# pipeline is intentionally stopped (STOP.flag) and the PHONE is the trading
# platform, so this cycle reports the phone instead of stale PC files.
#
# Every 30 minutes it asks the phone's LAN agent for engine_status (engine
# liveness + wallet + open positions with realized/unrealized PnL) and writes:
#   - markdown snapshot: <ReportDir>\phone-report-YYYYMMDD-HHMM.md
#   - one-line summary:  <LogFile>
# A failed/unreachable cycle is logged (ERROR) but writes no report file, so
# the newest report file's timestamp shows how long the phone was unreachable.
#
# Launch detached (WMI) so it survives Strata restarts:
#   Invoke-CimMethod -ClassName Win32_Process -MethodName Create -Arguments
#     @{CommandLine='powershell.exe -NoProfile -ExecutionPolicy Bypass -File
#     "C:\...\bybit-mobile-trader\supervisor-lan\phone-monitor.ps1"'}
# Stop: find the powershell process whose command line contains phone-monitor
# and Stop-Process it. NOT persistent across machine reboots (no Startup item
# on purpose -- ask the agent to relaunch after a reboot).
#
# RULE: keep this file PURE ASCII (PS 5.1 -File reads BOM-less UTF-8 as
# CP1252; non-ASCII dashes have broken scripts before).
param(
    [string]$PhoneIp = "192.168.0.101",
    [int]$Port = 18501,
    [int]$IntervalMinutes = 30,
    [string]$ReportDir,
    [string]$LogFile,
    [string]$SecretFile
)

$ErrorActionPreference = "Stop"
if (-not $ReportDir)  { $ReportDir  = Join-Path $PSScriptRoot "..\..\bybit\reports" }
if (-not $LogFile)    { $LogFile    = Join-Path $PSScriptRoot "..\..\bybit\phone-monitor.log" }
if (-not $SecretFile) { $SecretFile = Join-Path $PSScriptRoot "agent_secret.txt" }
if (-not (Test-Path $SecretFile)) { throw "Secret file not found: $SecretFile" }
if (-not (Test-Path $ReportDir))  { New-Item -ItemType Directory -Path $ReportDir -Force | Out-Null }

$secret = (Get-Content $SecretFile -Raw).Trim()
$uri    = "http://${PhoneIp}:${Port}/command"
$body   = '{"action":"engine_status"}'

function LogLine([string]$msg) {
    Add-Content -Path $LogFile -Value ("{0:yyyy-MM-dd HH:mm:ss} {1}" -f (Get-Date), $msg) -ErrorAction SilentlyContinue
}

function Signed([string]$v) {
    if ($v -and $v -notmatch '^-') { return "+$v" }
    return $v
}

while ($true) {
    $now = Get-Date
    try {
        $resp = Invoke-RestMethod -Uri $uri -Method Post -Body $body -ContentType "application/json" `
                -Headers @{ "X-Agent-Secret" = $secret } -TimeoutSec 10 -ErrorAction Stop

        $engine = $resp.engine
        $wallet = $resp.wallet
        $hbAge  = if ($null -ne $engine.heartbeat_age_ms) { [math]::Round($engine.heartbeat_age_ms / 1000) } else { "n/a" }
        $state  = if ($engine.running) { "RUNNING (heartbeat ${hbAge}s ago, thread alive: $($engine.thread_alive))" } else { "STOPPED" }

        # Sum unrealized PnL across positions for the headline.
        $total = 0.0
        foreach ($p in $resp.positions) { $total += [double]$p.pnl }

        $lines = New-Object System.Collections.Generic.List[string]
        $lines.Add("# Phone trader monitor -- $($now.ToString('yyyy-MM-dd HH:mm'))")
        $lines.Add("")
        $lines.Add("Platform: PHONE (Tecno Spark 5 Pro, $PhoneIp). PC pipeline: stopped (STOP.flag).")
        $lines.Add("")
        $lines.Add("Engine: $state")
        $lines.Add("Wallet: equity $($wallet.total_equity) USDT, available $($wallet.available_balance) USDT")
        $lines.Add("Total unrealized PnL: $(Signed ('{0:F4}' -f $total)) USDT")
        $lines.Add("")
        if ($resp.positions) {
            $lines.Add("| Symbol | Side | Qty | Entry | Unrealized | Realized |")
            $lines.Add("|--------|------|-----|-------|-----------|----------|")
            foreach ($p in $resp.positions) {
                $lines.Add("| $($p.symbol) | $($p.side) | $($p.size) | $($p.entry_price) | $(Signed $p.pnl) | $(Signed $p.realized_pnl) |")
            }
        } else {
            $lines.Add("No open positions reported.")
        }
        $lines.Add("")
        $lines.Add("Notes: Telegram watcher state is not visible via LAN (check the in-app menu).")
        $lines.Add("Exchange-side SL/TP/DCA orders persist independently of this monitor.")

        $name = "phone-report-{0:yyyyMMdd-HHmm}.md" -f $now
        $path = Join-Path $ReportDir $name
        [IO.File]::WriteAllLines($path, $lines)

        $posCount = if ($resp.positions) { @($resp.positions).Count } else { 0 }
        LogLine ("OK engine={0} hb={1}s equity={2} positions={3} unrealized_total={4} report={5}" -f `
            $(if ($engine.running) { "RUNNING" } else { "STOPPED" }), $hbAge, $wallet.total_equity, $posCount, (Signed ('{0:F4}' -f $total)), $name)
    } catch {
        # Phone unreachable / transient error: log and keep looping
        # (the supervisor-death lesson: one unhandled exception must not
        # kill the loop permanently).
        LogLine "ERROR engine_status failed: $($_.Exception.Message)"
    }

    Start-Sleep -Seconds ($IntervalMinutes * 60)
}
