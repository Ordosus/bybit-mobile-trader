# Wrapper: keeps the Telegram channel watcher alive; logs to telegram\watcher.log.
# Exits immediately if another instance of this wrapper is already running (no duplicates at logon).
# Exits cleanly when bybit\STOP.flag exists (stop control).
$env:PYTHONIOENCODING = 'utf-8'
$ws = 'C:\Users\Ordosus\Documents\Strata\Workspace'
$me = $MyInvocation.MyCommand.Path
$flag = Join-Path $ws 'bybit\STOP.flag'
$others = Get-CimInstance Win32_Process -Filter "Name='powershell.exe'" | Where-Object { $_.CommandLine -match [regex]::Escape($me) -and $_.ProcessId -ne $PID }
if ($others) { exit }
$log = Join-Path $ws 'telegram\watcher.log'
while ($true) {
    if (Test-Path $flag) { break }
    & "$ws\telegram\venv\Scripts\python.exe" "$ws\telegram\scan_signals.py" --watch --interval 120 *>> $log
    Start-Sleep -Seconds 10
}