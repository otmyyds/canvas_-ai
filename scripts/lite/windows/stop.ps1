$ErrorActionPreference = "Continue"
$root = [System.IO.Path]::GetFullPath($PSScriptRoot)
$run = Join-Path $root "data\run"
$backendPidFile = Join-Path $run "backend.pid"
$frontendPidFile = Join-Path $run "frontend.pid"
$runtimePrefix = (Join-Path $root "runtime") + "\"

function Test-OurPid([int]$procId) {
    if ($procId -le 0) { return $false }
    $p = Get-CimInstance Win32_Process -Filter "ProcessId = $procId" -ErrorAction SilentlyContinue
    if ($null -eq $p -or -not $p.ExecutablePath) { return $false }
    return $p.ExecutablePath.StartsWith($runtimePrefix, [System.StringComparison]::OrdinalIgnoreCase)
}

function Stop-OurPid([int]$procId) {
    if (-not (Test-OurPid $procId)) { return }
    Stop-Process -Id $procId -Force -ErrorAction SilentlyContinue
    Start-Sleep -Milliseconds 400
    if (Test-OurPid $procId) {
        & taskkill /PID $procId /T /F 2>$null | Out-Null
    }
    for ($n = 0; $n -lt 10 -and (Test-OurPid $procId); $n++) {
        Start-Sleep -Milliseconds 200
    }
}

# 优先按 PID 文件停止（校验属于本包进程，避免 PID 被其他软件复用时误杀）
foreach ($f in @($backendPidFile, $frontendPidFile)) {
    if (Test-Path $f) {
        $val = Get-Content $f -ErrorAction SilentlyContinue | Select-Object -First 1
        $pidNum = 0
        if ($val -and [int]::TryParse($val.Trim(), [ref]$pidNum)) {
            if (Test-OurPid $pidNum) { Stop-OurPid $pidNum }
        }
        Remove-Item $f -Force -ErrorAction SilentlyContinue
    }
}

# 兜底清理 PID 文件丢失后的本包残留：按可执行文件位于本包 runtime 目录识别，绝不误杀其他软件
$leftovers = @(Get-CimInstance Win32_Process -ErrorAction SilentlyContinue | Where-Object {
    $_.ExecutablePath -and $_.ExecutablePath.StartsWith($runtimePrefix, [System.StringComparison]::OrdinalIgnoreCase)
})
foreach ($p in $leftovers) {
    Stop-OurPid ([int]$p.ProcessId)
}

Remove-Item (Join-Path $run "frontend.port") -Force -ErrorAction SilentlyContinue
Write-Host "Doc Canvas 已停止。"
exit 0
