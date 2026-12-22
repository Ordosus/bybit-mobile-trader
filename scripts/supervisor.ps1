# Supervisor: keeps watcher+trader alive, watches heartbeats, writes status.
# - bybit\pipeline_status.json : machine-readable health snapshot (for reports)
# - bybit\supervisor.log       : one line per check
# Respects bybit\STOP.flag: idles while a stop is requested.
$ws = 'C:\Users\Ordosus\Documents\Strata\Workspace'
$flag = Join-Path $ws 'bybit\STOP.flag'
$statusFile = Join-Path $ws 'bybit\pipeline_status.json'
$logFile = Join-Path $ws 'bybit\supervisor.log'
$watcherHB = Join-Path $ws 'telegram\watcher_heartbeat.json'
$traderHB = Join-Path $ws 'bybit\trader_heartbeat.json'

function Is-Running($pattern) {
    @(Get-CimInstance Win32_Process | Where-Object { $_.CommandLine -match $pattern }).Count -gt 0
}

while ($true) {
    if (Test-Path $flag) {
        Start-Sleep -Seconds 30
        continue
    }
    $watcherAlive = Is-Running 'scan_signals\.py'
    $traderAlive = Is-Running 'auto_trader\.py'
    $wAge = if (Test-Path $watcherHB) { (Get-Date) - (Get-Item $watcherHB).LastWriteTime } else { [TimeSpan]::MaxValue }
    $tAge = if (Test-Path $traderHB) { (Get-Date) - (Get-Item $traderHB).LastWriteTime } else { [TimeSpan]::MaxValue }
    $restarted = @()
    # watcher: not running OR heartbeat older than 5 min (loop is 2 min)
    if (-not $watcherAlive -or $wAge.TotalSeconds -gt 300) {
        Start-Process powershell -ArgumentList '-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', "$ws\telegram\run_watcher.ps1" -WindowStyle Hidden
        $restarted += 'watcher'
    }
    # trader: not running OR heartbeat older than 2 min (loop is 15 s)
    if (-not $traderAlive -or $tAge.TotalSeconds -gt 120) {
        Start-Process powershell -ArgumentList '-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', "$ws\bybit\run_trader.ps1" -WindowStyle Hidden
        $restarted += 'trader'
    }
    $snap = [ordered]@{
        ts                = (Get-Date -Format o)
        watcher_alive     = [bool]$watcherAlive
        watcher_hb_age_s  = [math]::Round($wAge.TotalSeconds)
        trader_alive      = [bool]$traderAlive
        trader_hb_age_s   = [math]::Round($tAge.TotalSeconds)
        restarted_this_pass = $restarted
    }
    $snap | ConvertTo-Json | Set-Content -Path $statusFile -Encoding UTF8
    Add-Content -Path $logFile -Value ("{0} watcher={1} (hb {2}s) trader={3} (hb {4}s) restarted={5}" -f (Get-Date -Format o), [bool]$watcherAlive, [math]::Round($wAge.TotalSeconds), [bool]$traderAlive, [math]::Round($tAge.TotalSeconds), ($restarted -join ','))
    Start-Sleep -Seconds 60
}