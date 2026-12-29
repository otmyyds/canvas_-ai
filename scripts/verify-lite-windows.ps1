param(
    [Parameter(Mandatory=$true)][string]$PackageDir
)

# 打包自检：用打出来的包真实启动 -> 检查接口与页面 -> 停止 -> 确认端口释放
# 任一步失败都会以非零退出码报错，并尽力清理已启动进程，防止坏包被压缩发布
$ErrorActionPreference = "Stop"
$pkg = [System.IO.Path]::GetFullPath($PackageDir)
$runtimePrefix = (Join-Path $pkg "runtime") + "\"

function Get-PkgProcesses() {
    @(Get-CimInstance Win32_Process -ErrorAction SilentlyContinue | Where-Object {
        $_.ExecutablePath -and $_.ExecutablePath.StartsWith($runtimePrefix, [System.StringComparison]::OrdinalIgnoreCase)
    })
}

function Test-PortBusy([int]$port) {
    return @(Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue).Count -gt 0
}

Write-Host "=== 打包自检：验证包 $pkg ==="
if (Test-PortBusy 6002) {
    throw "打包自检失败：构建机的 6002 端口当前已被占用，无法确认是本包后端在提供服务。请先关闭占用 6002 的程序后重试（或临时用 -SkipVerify 跳过）。"
}
if ((Get-PkgProcesses).Count -gt 0) {
    throw "打包自检失败：该包目录下已有残留运行进程，请先关闭后再自检。"
}

$psExe = Join-Path $env:SystemRoot "System32\WindowsPowerShell\v1.0\powershell.exe"
if (-not (Test-Path $psExe)) { $psExe = "powershell" }
$ok = $false

try {
    & $psExe -NoProfile -ExecutionPolicy Bypass -File (Join-Path $pkg "start.ps1") -NoBrowser -Force
    if ($LASTEXITCODE -ne 0) {
        throw "start.ps1 返回非零退出码：$LASTEXITCODE"
    }

    function Get-ResponseText($resp) {
        if ($resp.Content -is [byte[]]) { return [System.Text.Encoding]::UTF8.GetString($resp.Content) }
        return [string]$resp.Content
    }
    $health = Invoke-WebRequest -UseBasicParsing -Uri "http://127.0.0.1:6002/actuator/health" -TimeoutSec 10
    $healthBody = Get-ResponseText $health
    if ($health.StatusCode -ne 200 -or $healthBody -notmatch '"UP"') {
        throw "后端健康检查响应异常：$healthBody"
    }
    $meta = Invoke-WebRequest -UseBasicParsing -Uri "http://127.0.0.1:6002/api/meta" -TimeoutSec 10
    $metaBody = Get-ResponseText $meta
    if ($meta.StatusCode -ne 200 -or $metaBody -notmatch '"code"\s*:\s*200') {
        throw "/api/meta 响应异常：$metaBody"
    }

    $portFile = Join-Path $pkg "data\run\frontend.port"
    $uiPort = 6001
    if (Test-Path $portFile) { $uiPort = [int]((Get-Content $portFile -Raw).Trim()) }
    $page = Invoke-WebRequest -UseBasicParsing -Uri "http://127.0.0.1:$uiPort" -TimeoutSec 10
    if ($page.StatusCode -ne 200) {
        throw "前端页面访问失败，状态码 $($page.StatusCode)"
    }

    & $psExe -NoProfile -ExecutionPolicy Bypass -File (Join-Path $pkg "stop.ps1")
    if ($LASTEXITCODE -ne 0) { throw "stop.ps1 返回非零退出码：$LASTEXITCODE" }
    for ($i = 0; $i -lt 15 -and ((Test-PortBusy 6002) -or (Test-PortBusy $uiPort)); $i++) {
        Start-Sleep -Milliseconds 500
    }
    if ((Test-PortBusy 6002) -or (Test-PortBusy $uiPort)) {
        throw "stop.ps1 执行后端口仍未释放（6002 或前端端口仍在监听），可能存在进程未被正确停止"
    }
    if ((Get-PkgProcesses).Count -gt 0) {
        throw "stop.ps1 后仍有本包运行时进程残留"
    }

    Write-Host "=== 打包自检通过：启动、健康检查、API、前端页面与停止清理全部正常 ==="
    $ok = $true
} finally {
    if (-not $ok) {
        & $psExe -NoProfile -ExecutionPolicy Bypass -File (Join-Path $pkg "stop.ps1")
        foreach ($p in (Get-PkgProcesses)) {
            Stop-Process -Id ([int]$p.ProcessId) -Force -ErrorAction SilentlyContinue
        }
    }
}