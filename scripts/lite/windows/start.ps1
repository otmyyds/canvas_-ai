param(
    [switch]$NoBrowser,
    [int]$FrontendPort = 0,
    [switch]$Force
)

$ErrorActionPreference = "Stop"
$root = [System.IO.Path]::GetFullPath($PSScriptRoot)
$utf8Bom = New-Object System.Text.UTF8Encoding($true)

Write-Host "============================================================"

# 0. 防呆：检查是否直接在不完整目录或压缩软件临时目录运行
if (-not (Test-Path (Join-Path $root "runtime\jre\bin\java.exe")) -or
    -not (Test-Path (Join-Path $root "runtime\node\node.exe")) -or
    -not (Test-Path (Join-Path $root "app\doc-canvas.jar"))) {
    Write-Host "程序文件不完整，无法启动。"
    Write-Host "请不要直接在压缩包里双击运行！请先右键压缩包 -> '全部解压' 到一个普通文件夹（例如 D:\DocCanvas-Lite），再双击 start.bat。"
    Write-Host "============================================================"
    exit 1
}

if (-not $Force -and -not $NoBrowser) {
    $tempRoot = [System.IO.Path]::GetFullPath($env:TEMP)
    if ($root.StartsWith($tempRoot, [System.StringComparison]::OrdinalIgnoreCase) -or $root -match 'Rar\$') {
        Write-Host "检测到当前程序位于临时文件夹中（可能是直接在压缩包里双击打开的）："
        Write-Host "  $root"
        Write-Host "在临时目录运行会导致画布数据在重启或清理临时文件后丢失！"
        Write-Host "强烈建议先退出，把压缩包完整解压到 D 盘等普通文件夹后再启动。"
        try {
            $ans = Read-Host "确认仍要在临时目录运行吗？输入 y 继续，直接回车退出"
        } catch {
            $ans = ""
        }
        if ($ans -ne "y" -and $ans -ne "Y") {
            Write-Host "已退出。请先把压缩包完整解压后再运行 start.bat。"
            exit 1
        }
    }
}

# 读取同目录 config.env
$configFile = Join-Path $root "config.env"
if (Test-Path $configFile) {
    Get-Content -Path $configFile -Encoding UTF8 | ForEach-Object {
        $line = $_.TrimStart([char]0xFEFF).Trim()
        if ($line.Length -eq 0 -or $line.StartsWith("#")) { return }
        $parts = $line.Split("=", 2)
        if ($parts.Length -ne 2) { return }
        $key = $parts[0].Trim()
        $value = $parts[1].Trim()
        if (-not $key -or $key -notmatch '^[A-Za-z_][A-Za-z0-9_]*$') { return }
        [Environment]::SetEnvironmentVariable($key, $value, "Process")
    }
}

if ($FrontendPort -le 0) {
    $configuredPort = 0
    if ($env:FRONTEND_PORT -and [int]::TryParse($env:FRONTEND_PORT, [ref]$configuredPort) -and $configuredPort -gt 0) {
        $FrontendPort = $configuredPort
    } else {
        $FrontendPort = 6001
    }
}

$data = Join-Path $root "data"
$logs = Join-Path $data "logs"
$run = Join-Path $data "run"
$backendPidFile = Join-Path $run "backend.pid"
$frontendPidFile = Join-Path $run "frontend.pid"
$frontendPortFile = Join-Path $run "frontend.port"
$backendPort = 6002
$backendUrl = "http://127.0.0.1:$backendPort"
$runtimePrefix = (Join-Path $root "runtime") + "\"

New-Item -ItemType Directory -Force -Path $data, $logs, $run | Out-Null
$env:DOC_CANVAS_DATA_DIR = $data
$env:HOSTNAME = "127.0.0.1"

# 首次启动生成本机 JWT 密钥并持久化（若文件损坏或过短则自动重新生成）
$secretFile = Join-Path $data "jwt.secret"
if (-not $env:JWT_SECRET) {
    $secret = ""
    if (Test-Path $secretFile) {
        $secret = (Get-Content $secretFile -Raw -ErrorAction SilentlyContinue)
        if ($secret) { $secret = ($secret -replace '\s', '') }
    }
    if (-not $secret -or $secret.Length -lt 64) {
        try {
            $bytes = New-Object byte[] 32
            $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
            $rng.GetBytes($bytes)
            $secret = -join ($bytes | ForEach-Object { $_.ToString("x2") })
            [System.IO.File]::WriteAllText($secretFile, $secret, (New-Object System.Text.UTF8Encoding($false)))
        } catch {
            Write-Host "无法写入密钥文件 $secretFile ，请检查当前文件夹是否有写入权限。"
            Write-Host "建议把程序移到 D 盘普通文件夹后再运行，不要放在 C:\Program Files 等系统目录。"
            exit 1
        }
    }
    $env:JWT_SECRET = $secret
}

function Get-OurRuntimeProcesses() {
    @(Get-CimInstance Win32_Process -ErrorAction SilentlyContinue | Where-Object {
        $_.ExecutablePath -and $_.ExecutablePath.StartsWith($runtimePrefix, [System.StringComparison]::OrdinalIgnoreCase)
    })
}

function Test-OurPid([int]$procId) {
    if ($procId -le 0) { return $false }
    $p = Get-CimInstance Win32_Process -Filter "ProcessId = $procId" -ErrorAction SilentlyContinue
    if ($null -eq $p -or -not $p.ExecutablePath) { return $false }
    return $p.ExecutablePath.StartsWith($runtimePrefix, [System.StringComparison]::OrdinalIgnoreCase)
}

function Stop-OurPid([int]$procId) {
    if (-not (Test-OurPid $procId)) { return }
    Stop-Process -Id $procId -Force -ErrorAction SilentlyContinue
    for ($n = 0; $n -lt 10; $n++) {
        if (-not (Test-OurPid $procId)) { return }
        Start-Sleep -Milliseconds 300
    }
    if (Test-OurPid $procId) {
        & taskkill /PID $procId /T /F 2>$null | Out-Null
    }
}

function Clear-OurLeftoverProcesses() {
    foreach ($p in (Get-OurRuntimeProcesses)) {
        Stop-OurPid ([int]$p.ProcessId)
    }
}

function Test-PortInUse([int]$port) {
    $conns = @(Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue)
    return $conns.Count -gt 0
}

function Get-PortOwners([int]$port) {
    return @(Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue |
        Select-Object -ExpandProperty OwningProcess -Unique)
}

function Read-PidFile([string]$file) {
    if (-not (Test-Path $file)) { return 0 }
    $raw = Get-Content $file -ErrorAction SilentlyContinue | Select-Object -First 1
    $pidNum = 0
    if ($raw -and [int]::TryParse($raw.Trim(), [ref]$pidNum)) { return $pidNum }
    return 0
}

function Test-HttpOk([string]$url) {
    try {
        $r = Invoke-WebRequest -UseBasicParsing -Uri $url -TimeoutSec 5 -ErrorAction Stop
        return ($r.StatusCode -ge 200 -and $r.StatusCode -lt 400)
    } catch {
        return $false
    }
}

function Show-FriendlyError([string]$title, [string[]]$logFiles) {
    Write-Host "============================================================"
    Write-Host $title
    $allText = ""
    foreach ($lf in $logFiles) {
        if (Test-Path $lf) {
            $lines = @(Get-Content $lf -Tail 150 -ErrorAction SilentlyContinue)
            $allText += "`n" + ($lines -join "`n")
        }
    }
    if ($allText -match "already in use|BindException") { Write-Host "原因：端口被其他程序占用。" }
    if ($allText -match "JWT_SECRET") { Write-Host "原因：登录密钥初始化失败，请检查 data 文件夹权限。" }
    if ($allText -match "AccessDeniedException|Permission denied") { Write-Host "原因：没有文件夹写入权限，请勿把程序放在 C:\Program Files 等需要管理员权限的目录中。" }
    if ($allText -match "database is locked|SQLITE_BUSY|SqliteBusy") { Write-Host "原因：本地数据库正被另一个运行中的实例占用，请先双击 stop.bat 再启动。" }
    if ($allText -match "No space left") { Write-Host "原因：磁盘剩余空间不足。" }
    foreach ($lf in $logFiles) {
        if (Test-Path $lf) {
            Write-Host "日志末尾片段（$lf）："
            Get-Content $lf -Tail 12 -ErrorAction SilentlyContinue | ForEach-Object { Write-Host "  $_" }
        }
    }
    Write-Host "提示：你的画布数据保存在 $data 文件夹里，没有丢失。"
    Write-Host "如果无法解决，可将 data\logs 文件夹打包发给开发者协助排查。"
    Write-Host "============================================================"
}

# 1. 已在运行则直接复用（严格校验 PID 确实属于本包 runtime，避免 PID 被复用误判）
$oldBp = Read-PidFile $backendPidFile
$oldFp = Read-PidFile $frontendPidFile
$uiPort = $FrontendPort
if (Test-Path $frontendPortFile) {
    $sp = 0
    if ([int]::TryParse(((Get-Content $frontendPortFile -Raw).Trim()), [ref]$sp) -and $sp -gt 0) { $uiPort = $sp }
}
if (($oldBp -gt 0 -and (Test-OurPid $oldBp)) -or ($oldFp -gt 0 -and (Test-OurPid $oldFp))) {
    $frontendUrl = "http://127.0.0.1:$uiPort"
    Write-Host "Doc Canvas 已经在运行中。"
    Write-Host "如果页面没有打开，请访问 $frontendUrl"
    Write-Host "如需重启，请先双击 stop.bat 再双击 start.bat。"
    Write-Host "============================================================"
    if (-not $NoBrowser) { Start-Process $frontendUrl }
    exit 0
}
Remove-Item $backendPidFile, $frontendPidFile -Force -ErrorAction SilentlyContinue

# 2. 后端端口固定 6002：自动清理本包残留；外部软件占用则报出具体软件名（方案 1）
if (Test-PortInUse $backendPort) {
    $cleaned = $false
    foreach ($ownerPid in (Get-PortOwners $backendPort)) {
        if (Test-OurPid $ownerPid) {
            Stop-OurPid ([int]$ownerPid)
            $cleaned = $true
        }
    }
    if ($cleaned) {
        for ($n = 0; $n -lt 10 -and (Test-PortInUse $backendPort); $n++) { Start-Sleep -Milliseconds 500 }
    }
    if (Test-PortInUse $backendPort) {
        Write-Host "无法启动：后端所需端口 6002 已被其他软件占用。"
        foreach ($ownerPid in (Get-PortOwners $backendPort)) {
            $proc = Get-Process -Id $ownerPid -ErrorAction SilentlyContinue
            $pname = if ($proc) { $proc.ProcessName } else { "未知进程" }
            Write-Host "  占用进程：$pname（PID：$ownerPid）"
        }
        Write-Host "处理方法：请打开任务管理器关闭上述软件，然后重新双击 start.bat。"
        Write-Host "（轻量版前端固定连接 6002 端口，请不要强行结束不认识的系统进程。）"
        Write-Host "============================================================"
        exit 1
    }
}

# 3. 前端端口自动避让（优先 6001，被外部软件占用时自动往后找；自动清理本包前端残留）
$chosenFrontendPort = 0
$limit = $FrontendPort + 30
for ($candidate = $FrontendPort; $candidate -le $limit; $candidate++) {
    if ($candidate -eq $backendPort) { continue }
    if (Test-PortInUse $candidate) {
        $owners = Get-PortOwners $candidate
        $onlyOurs = ($owners.Count -gt 0)
        foreach ($op in $owners) { if (-not (Test-OurPid $op)) { $onlyOurs = $false } }
        if ($onlyOurs) {
            foreach ($op in $owners) { Stop-OurPid ([int]$op) }
            for ($n = 0; $n -lt 10 -and (Test-PortInUse $candidate); $n++) { Start-Sleep -Milliseconds 500 }
        }
    }
    if (-not (Test-PortInUse $candidate)) {
        $chosenFrontendPort = $candidate
        break
    }
}
if ($chosenFrontendPort -le 0) {
    Write-Host "未找到可用的前端端口（尝试范围 $FrontendPort~$limit），请关闭部分软件后重试。"
    exit 1
}
if ($chosenFrontendPort -ne $FrontendPort) {
    Write-Host "提示：默认前端端口 $FrontendPort 正被其他软件使用，已自动改用 $chosenFrontendPort（启动完成后会自动打开正确地址）。"
}
$FrontendPort = $chosenFrontendPort
$frontendUrl = "http://127.0.0.1:$FrontendPort"
$env:PORT = "$FrontendPort"
[System.IO.File]::WriteAllText($frontendPortFile, "$FrontendPort", (New-Object System.Text.UTF8Encoding($false)))

$java = Join-Path $root "runtime\jre\bin\java.exe"
$node = Join-Path $root "runtime\node\node.exe"
$jar = Join-Path $root "app\doc-canvas.jar"
$web = Join-Path $root "web"
$serverJs = Join-Path $web "server.js"

Write-Host "正在启动 Doc Canvas..."
Write-Host "首次启动或电脑配置较低时可能需要 1~2 分钟，浏览器自动打开即代表成功，请勿中途关闭。"

# 参数以完整字符串传入并显式给路径加双引号，确保解压路径含空格/中文也能正常启动
$backendArgs = '-Xms256m -Xmx640m -Djava.awt.headless=true -Dfile.encoding=UTF-8 -jar "{0}" --spring.profiles.active=lite --server.port={1} "--app.cors.allowed-origins[0]=http://127.0.0.1:{2}" "--app.cors.allowed-origins[1]=http://localhost:{2}"' -f $jar, $backendPort, $FrontendPort
$backend = Start-Process -FilePath $java `
    -ArgumentList $backendArgs `
    -WorkingDirectory $root `
    -RedirectStandardOutput (Join-Path $logs "backend.log") `
    -RedirectStandardError (Join-Path $logs "backend.err.log") `
    -WindowStyle Hidden -PassThru
$backend.Id | Set-Content -Path $backendPidFile -Encoding ascii

$frontend = Start-Process -FilePath $node `
    -ArgumentList ('"{0}"' -f $serverJs) `
    -WorkingDirectory $web `
    -RedirectStandardOutput (Join-Path $logs "frontend.log") `
    -RedirectStandardError (Join-Path $logs "frontend.err.log") `
    -WindowStyle Hidden -PassThru
$frontend.Id | Set-Content -Path $frontendPidFile -Encoding ascii

function Stop-LaunchedProcesses() {
    Stop-OurPid $backend.Id
    Stop-OurPid $frontend.Id
    Remove-Item $backendPidFile, $frontendPidFile -Force -ErrorAction SilentlyContinue
}

# 后端健康检查：最长 180 秒；进程中途退出立即报错
$sw = [System.Diagnostics.Stopwatch]::StartNew()
$backendReady = $false
$lastReport = 0
while ($sw.Elapsed.TotalSeconds -lt 180) {
    if (Test-HttpOk "$backendUrl/actuator/health") { $backendReady = $true; break }
    $backend.Refresh()
    if ($backend.HasExited) {
        Write-Host "检测到后端进程启动后提前退出，正在读取原因..."
        break
    }
    $sec = [int]$sw.Elapsed.TotalSeconds
    if ($sec -ge 5 -and $sec -ne $lastReport -and ($sec % 5) -eq 0) {
        Write-Host "正在等待后端服务启动，已等待 $sec 秒..."
        $lastReport = $sec
    }
    Start-Sleep -Milliseconds 800
}
if (-not $backendReady) {
    Show-FriendlyError "后端启动失败" @((Join-Path $logs "backend.log"), (Join-Path $logs "backend.err.log"))
    Stop-LaunchedProcesses
    exit 1
}

Write-Host "后端已就绪，正在确认前端页面..."
$swFront = [System.Diagnostics.Stopwatch]::StartNew()
$frontendReady = $false
while ($swFront.Elapsed.TotalSeconds -lt 60) {
    if (Test-HttpOk $frontendUrl) { $frontendReady = $true; break }
    $frontend.Refresh()
    if ($frontend.HasExited) {
        Write-Host "检测到前端进程启动后提前退出。"
        break
    }
    Start-Sleep -Milliseconds 800
}
if (-not $frontendReady) {
    Show-FriendlyError "前端启动失败" @((Join-Path $logs "frontend.log"), (Join-Path $logs "frontend.err.log"))
    Stop-LaunchedProcesses
    exit 1
}

Write-Host "============================================================"
Write-Host "启动完成！访问地址：$frontendUrl"
Write-Host "首次进入页面已预填默认账号，按提示确认即可创建本地管理员。"
Write-Host "数据目录：$data"
Write-Host "关闭程序请双击：stop.bat（此窗口关闭不影响后台运行）"
Write-Host "============================================================"
if (-not $NoBrowser) {
    Start-Process $frontendUrl
    Write-Host "本窗口将在 5 秒后自动关闭，程序会在后台继续运行..."
    Start-Sleep -Seconds 5
}
exit 0