# Control script for the signal watcher + auto trader.
# Usage: powershell -File bybit\pipeline.ps1 -Mode Stop|Start|Status
param([Parameter(Mandatory = $true)][string]$Mode)
$ws = 'C:\Users\Ordosus\Documents\Strata\Workspace'
$flag = Join-Path $ws 'bybit\STOP.flag'
$pattern = 'scan_signals\.py|auto_trader\.py|run_watcher\.ps1|run_trader\.ps1'

if ($Mode -eq 'Stop') {
    New-Item -ItemType File -Path $flag -Force | Out-Null
    $procs = Get-CimInstance Win32_Process | Where-Object {
        ($_.Name -in @('python.exe', 'powershell.exe')) -and ($_.CommandLine -match $pattern)
    }
    foreach ($p in $procs) { Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue }
    Write-Output "stopped: $($procs.Count) processes; stop flag set"
}
elseif ($Mode -eq 'Start') {
    if (Test-Path $flag) { Remove-Item $flag -Force }
    foreach ($w in @("$ws\telegram\run_watcher.ps1", "$ws\bybit\run_trader.ps1")) {
        Start-Process powershell -ArgumentList '-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', $w -WindowStyle Hidden
    }
    Write-Output 'started: watcher + trader wrappers (duplicate guard active)'
}
else {
    Get-CimInstance Win32_Process | Where-Object { $_.CommandLine -match $pattern } |
        Select-Object ProcessId, Name, CreationDate | Format-Table -AutoSize
}