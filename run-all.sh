#!/usr/bin/env bash
# 一键启动（源码，Linux/macOS）：先检查本机环境，不满足且存在 Docker 时改用 Docker 启动
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
COMPOSE_FILE="$ROOT/infra/docker-compose.yml"
COMPOSE_APP_FILE="$ROOT/infra/docker-compose.app.yml"
ENV_FILE="$ROOT/.env"

cd "$ROOT"

if [ ! -f "$ENV_FILE" ]; then
  echo "缺少 .env：请从 .env.example 复制一份并填写 JWT_SECRET。" >&2
  exit 1
fi

# 读取 .env，仅解析 KEY=VALUE，避免把注释当成配置
load_env() {
  while IFS= read -r line || [ -n "$line" ]; do
    line="${line#$'\xEF\xBB\xBF'}"
    line="${line%$'\r'}"
    line="${line#"${line%%[![:space:]]*}"}"
    line="${line%"${line##*[![:space:]]}"}"
    [ -z "$line" ] && continue
    case "$line" in
      \#*) continue ;;
    esac
    case "$line" in
      *=*) ;;
      *) continue ;;
    esac
    local key="${line%%=*}"
    local value="${line#*=}"
    key="$(printf '%s' "$key" | sed 's/^[[:space:]]*//;s/[[:space:]]*$//')"
    value="$(printf '%s' "$value" | sed 's/^[[:space:]]*//;s/[[:space:]]*$//')"
    [ -z "$key" ] && continue
    export "$key=$value"
  done < "$ENV_FILE"
}

load_env

BACKEND_PORT="${SERVER_PORT:-6002}"
FRONTEND_PORT="${FRONTEND_PORT:-6001}"

has_cmd() {
  command -v "$1" >/dev/null 2>&1
}

java_major=0
if has_cmd javac; then
  java_output="$(javac -version 2>&1 || true)"
  if [[ "$java_output" =~ javac[[:space:]]+([0-9]+) ]]; then
    java_major="${BASH_REMATCH[1]}"
  fi
fi

node_major=0
if has_cmd node; then
  node_output="$(node -v 2>&1 || true)"
  if [[ "$node_output" =~ v?([0-9]+) ]]; then
    node_major="${BASH_REMATCH[1]}"
  fi
fi

missing=()
if [ "$java_major" -eq 0 ]; then
  missing+=("JDK 21（未找到 javac）")
elif [ "$java_major" -lt 21 ]; then
  missing+=("JDK 21（当前 $java_major）")
fi
if ! has_cmd mvn; then
  missing+=("Maven")
fi
if [ "$node_major" -eq 0 ]; then
  missing+=("Node.js 20+（未找到 node）")
elif [ "$node_major" -lt 20 ]; then
  missing+=("Node.js 20+（当前 $node_major）")
fi

docker_ready=false
if has_cmd docker && docker compose version >/dev/null 2>&1 && docker info >/dev/null 2>&1; then
  docker_ready=true
fi

if [ ${#missing[@]} -eq 0 ]; then
  if [ "$docker_ready" != true ]; then
    echo "本机开发环境满足，但未检测到可用的 Docker（需要 Docker Engine 和 docker compose 来运行 PostgreSQL / Redis / RustFS）。" >&2
    exit 1
  fi

  echo "==> 本机环境满足（JDK $java_major / Maven / Node $node_major），使用本机进程启动"
  echo "==> 启动基础设施：PostgreSQL / Redis / RustFS"
  docker compose -f "$COMPOSE_FILE" up -d

  for container in doc-canvas-postgres doc-canvas-redis; do
    echo "==> 等待 $container 就绪"
    ready=false
    for _ in $(seq 1 60); do
      status="$(docker inspect --format '{{.State.Health.Status}}' "$container" 2>/dev/null || true)"
      if [ "$status" = "healthy" ]; then
        ready=true
        break
      fi
      sleep 2
    done
    if [ "$ready" != true ]; then
      echo "$container 未在 120 秒内就绪，用 docker compose -f infra/docker-compose.yml logs 看原因。" >&2
      exit 1
    fi
  done
  echo "==> 基础设施就绪"

  mkdir -p "$ROOT/logs"
  echo "==> 启动后端"
  echo "首次启动需要初始化数据库和下载依赖，大约需要 20-60 秒，请耐心等待..."
  export SERVER_PORT="$BACKEND_PORT"
  (
    nohup mvn -f "$ROOT/backend/pom.xml" -Dspring-boot.run.profiles=dev spring-boot:run \
      >"$ROOT/logs/backend.log" 2>&1 &
    echo $! >"$ROOT/logs/backend.pid"
  )

  backend_ready=false
  for i in $(seq 1 120); do
    if node -e 'fetch(process.argv[1]).then(r=>process.exit(r.status<400?0:1)).catch(()=>process.exit(1))' "http://localhost:$BACKEND_PORT/actuator/health" >/dev/null 2>&1; then
      backend_ready=true
      break
    fi
    if [ $((i % 10)) -eq 0 ]; then
      echo "正在等待后端服务启动，已等待 ${i} 秒..."
    fi
    backend_pid="$(cat "$ROOT/logs/backend.pid" 2>/dev/null || true)"
    if [ -n "$backend_pid" ] && ! kill -0 "$backend_pid" 2>/dev/null; then
      break
    fi
    sleep 1
  done
  if [ "$backend_ready" != true ]; then
    echo "后端启动失败，日志：$ROOT/logs/backend.log" >&2
    tail -n 30 "$ROOT/logs/backend.log" 2>/dev/null || true
    kill "$(cat "$ROOT/logs/backend.pid" 2>/dev/null || true)" 2>/dev/null || true
    exit 1
  fi

  if [ ! -d "$ROOT/frontend/node_modules" ]; then
    echo "==> 安装前端依赖"
    npm --prefix "$ROOT/frontend" ci
  fi
  echo "==> 启动前端"
  (
    cd "$ROOT/frontend"
    nohup npm run dev -- -p "$FRONTEND_PORT" >"$ROOT/logs/frontend.log" 2>&1 &
    echo $! >"$ROOT/logs/frontend.pid"
  )

  frontend_ready=false
  for _ in $(seq 1 90); do
    if node -e 'fetch(process.argv[1]).then(r=>process.exit(r.status<400?0:1)).catch(()=>process.exit(1))' "http://localhost:$FRONTEND_PORT" >/dev/null 2>&1; then
      frontend_ready=true
      break
    fi
    sleep 1
  done
  if [ "$frontend_ready" != true ]; then
    echo "前端启动失败，日志：$ROOT/logs/frontend.log" >&2
    tail -n 30 "$ROOT/logs/frontend.log" 2>/dev/null || true
    kill "$(cat "$ROOT/logs/frontend.pid" 2>/dev/null || true)" 2>/dev/null || true
    exit 1
  fi

  echo ""
  echo "前端       http://localhost:$FRONTEND_PORT/app"
  echo "后端健康   http://localhost:$BACKEND_PORT/actuator/health"
  echo "RustFS     http://localhost:9001"
  echo "日志       logs/backend.log、logs/frontend.log"
  echo "停止程序   kill \$(cat logs/backend.pid) \$(cat logs/frontend.pid)"
  exit 0
fi

missing_text="$(printf '%s; ' "${missing[@]}")"
missing_text="${missing_text%; }"
echo "==> 本机环境不满足：$missing_text"
if [ "$docker_ready" != true ]; then
  echo "未检测到可用的 Docker（需要 Docker Engine 和 docker compose）。本机环境不满足且无法使用 Docker，启动失败。" >&2
  exit 1
fi

echo "==> 检测到 Docker，改用 Docker 构建并启动完整服务（首次构建需要几分钟）"
docker compose --env-file "$ENV_FILE" -f "$COMPOSE_FILE" -f "$COMPOSE_APP_FILE" up -d --build

echo ""
echo "Docker 启动命令已提交，容器正在后台启动。"
echo "前端       http://localhost:6001/app"
echo "后端健康   http://localhost:6002/actuator/health"
echo "RustFS     http://localhost:9001"
echo "查看日志   docker compose --env-file .env -f infra/docker-compose.yml -f infra/docker-compose.app.yml logs -f"
echo "停止服务   docker compose --env-file .env -f infra/docker-compose.yml -f infra/docker-compose.app.yml down"
