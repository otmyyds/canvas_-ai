# 一键启动（源码）：先检查本机环境，不满足且存在 Docker 时改用 Docker 启动
$ErrorActionPreference = "Stop"

$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$composeFile = Join-Path $root "infra\docker-compose.yml"
$composeAppFile = Join-Path $root "infra\docker-compose.app.yml"
$envFile = Join-Path $root ".env"

Set-Location $root

if (-not (Test-Path $envFile)) {
    Write-Host "缺少 .env：请从 .env.example 复制一份并填写 JWT_SECRET。" -ForegroundColor Red
    exit 1
}

function Test-Tool([string]$name) {
    return [bool](Get-Command $name -ErrorAction SilentlyContinue)
}

function Get-JavaMajor {
    if (-not (Test-Tool "javac")) {
        return 0
    }
    $output = (& javac -version 2>&1 | Out-String).Trim()
    if ($output -match 'javac\s+(\d+)') {
        return [int]$Matches[1]
    }
    return 0
}

function Get-NodeMajor {
    if (-not (Test-Tool "node")) {
        return 0
    }
    $output = (& node -v 2>&1 | Out-String).Trim()
    if ($output -match 'v?(\d+)') {
        return [int]$Matches[1]
    }
    return 0
}

function Test-DockerReady {
    if (-not (Test-Tool "docker")) {
        return $false
    }
    & docker compose version *> $null
    if ($LASTEXITCODE -ne 0) {
        return $false
    }
    & docker info *> $null
    return $LASTEXITCODE -eq 0
}

$javaMajor = Get-JavaMajor
$nodeMajor = Get-NodeMajor
$missing = @()
if ($javaMajor -eq 0) {
    $missing += "JDK 21（未找到 javac）"
} elseif ($javaMajor -lt 21) {
    $missing += "JDK 21（当前 $javaMajor）"
}
if (-not (Test-Tool "mvn")) {
    $missing += "Maven"
}
if ($nodeMajor -eq 0) {
    $missing += "Node.js 20+（未找到 node）"
} elseif ($nodeMajor -lt 20) {
    $missing += "Node.js 20+（当前 $nodeMajor）"
}

$dockerReady = Test-DockerReady

if ($missing.Count -eq 0) {
    if (-not $dockerReady) {
        Write-Host "本机开发环境满足，但未检测到可用的 Docker（需要启动 Docker Desktop 并支持 docker compose）来运行 PostgreSQL / Redis / RustFS。" -ForegroundColor Red
        exit 1
    }

    Write-Host "==> 本机环境满足（JDK $javaMajor / Maven / Node $nodeMajor），使用本机进程启动"
    Write-Host "==> 启动基础设施：PostgreSQL / Redis / RustFS"
    & docker compose -f $composeFile up -d
    if ($LASTEXITCODE -ne 0) {
        Write-Host "docker compose 启动失败，请确认 Docker Desktop 已运行。" -ForegroundColor Red
        exit 1
    }

    # 只等带 healthcheck 的容器（rustfs 没配 healthcheck，容器起来即可用）
    $healthTargets = @("doc-canvas-postgres", "doc-canvas-redis")
    foreach ($container in $healthTargets) {
        Write-Host "==> 等待 $container 就绪"
        $ready = $false
        for ($i = 0; $i -lt 60; $i++) {
            $status = & docker inspect --format "{{.State.Health.Status}}" $container 2>$null
            if ($status -eq "healthy") {
                $ready = $true
                break
            }
            Start-Sleep -Seconds 2
        }
        if (-not $ready) {
            Write-Host "$container 未在 120 秒内就绪，用 docker compose -f infra/docker-compose.yml logs 看原因。" -ForegroundColor Red
            exit 1
        }
    }
    Write-Host "==> 基础设施就绪"

    Write-Host "==> 启动后端（新窗口，首次启动需要初始化数据库和下载依赖，约 20-60 秒，请勿关闭窗口）"
    Start-Process powershell -ArgumentList @("-NoExit", "-NoProfile", "-File", (Join-Path $root "run-backend.ps1"))

    Write-Host "==> 启动前端（新窗口，首次约 5 秒，请稍候）"
    Start-Process powershell -ArgumentList @("-NoExit", "-NoProfile", "-File", (Join-Path $root "run-frontend.ps1"))

    Write-Host ""
    Write-Host "前端       http://localhost:6001/app"
    Write-Host "后端健康   http://localhost:6002/actuator/health"
    Write-Host "RustFS     http://localhost:9001"
    Write-Host ""
    Write-Host "两个窗口各自打印日志，等后端打出 Started DocCanvasApplication 后再访问。" -ForegroundColor Green
    exit 0
}

Write-Host "==> 本机环境不满足：$($missing -join '、')"
if (-not $dockerReady) {
    Write-Host "未检测到可用的 Docker（需要 Docker Desktop 和 docker compose）。本机环境不满足且无法使用 Docker，启动失败。" -ForegroundColor Red
    exit 1
}

Write-Host "==> 检测到 Docker，改用 Docker 构建并启动完整服务（首次构建需要几分钟）"
& docker compose --env-file $envFile -f $composeFile -f $composeAppFile up -d --build
if ($LASTEXITCODE -ne 0) {
    Write-Host "Docker 启动失败，请查看上面的构建日志。" -ForegroundColor Red
    exit 1
}

Write-Host ""
Write-Host "Docker 启动命令已提交，容器正在后台启动。"
Write-Host "前端       http://localhost:6001/app"
Write-Host "后端健康   http://localhost:6002/actuator/health"
Write-Host "RustFS     http://localhost:9001"
Write-Host "查看日志   docker compose --env-file .env -f infra/docker-compose.yml -f infra/docker-compose.app.yml logs -f"
Write-Host "停止服务   docker compose --env-file .env -f infra/docker-compose.yml -f infra/docker-compose.app.yml down"
