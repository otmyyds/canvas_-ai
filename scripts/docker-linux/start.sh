#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$ROOT"

if ! command -v docker >/dev/null 2>&1; then
  echo "未找到 docker，请先安装 Docker Engine 或 Docker Desktop。" >&2
  exit 1
fi
if ! docker compose version >/dev/null 2>&1; then
  echo "当前 Docker 不支持 docker compose 子命令，请升级 Docker。" >&2
  exit 1
fi
if ! docker info >/dev/null 2>&1; then
  echo "Docker 服务未启动，请先启动 Docker 后重试。" >&2
  exit 1
fi
if [ ! -f config.env ]; then
  echo "缺少 config.env，请从解压目录运行本脚本。" >&2
  exit 1
fi

# 每次从 config.env 生成 .env，用户只需维护 config.env
# 统一去掉 CRLF 的回车符 \r，避免 Windows 保存过的配置把 \r 带进容器环境变量值
tr -d '\r' < config.env > .env
chmod 600 .env

# 未在 config.env 填写合法的 JWT_SECRET（至少 64 位十六进制）时生成并持久化本机密钥
# 注意：不能简单用 ^JWT_SECRET=.+ 判断非空，否则 CRLF 的 \r 会被误判成已有密钥
if ! grep -Eq '^JWT_SECRET=[0-9A-Fa-f]{64,}$' .env; then
  secret_file="$ROOT/.jwt.secret"
  if [ -f "$secret_file" ]; then
    jwt="$(cat "$secret_file")"
  else
    jwt="$(head -c 32 /dev/urandom | od -An -tx1 | tr -d ' \n')"
    printf '%s' "$jwt" >"$secret_file"
    chmod 600 "$secret_file"
  fi
  tmp="$(mktemp)"
  awk -v secret="$jwt" '
    /^JWT_SECRET=/ && !done { print "JWT_SECRET=" secret; done=1; next }
    { print }
    END { if (!done) print "JWT_SECRET=" secret }
  ' .env >"$tmp"
  mv "$tmp" .env
  chmod 600 .env
fi

echo "正在启动 Doc Canvas（Docker 版）..."
echo "首次启动需要拉取基础镜像并构建前后端镜像，可能需要几分钟；期间会输出 Docker 构建进度，请勿关闭终端。"
if ! docker compose --env-file .env up -d --build; then
  echo "Docker 启动失败，请查看上方日志；可运行 ./logs.sh 查看容器日志。" >&2
  exit 1
fi

if command -v curl >/dev/null 2>&1; then
  echo "容器已启动，正在等待后端服务就绪..."
  ready=false
  for i in $(seq 1 150); do
    if curl -fsS --max-time 2 "http://127.0.0.1:6002/actuator/health" >/dev/null 2>&1; then
      ready=true
      break
    fi
    if [ $((i % 10)) -eq 0 ]; then
      echo "正在等待后端服务启动，已等待 ${i} 秒..."
    fi
    sleep 1
  done
  if [ "$ready" = true ]; then
    echo "后端已就绪。"
  else
    echo "后端仍未就绪，请运行 ./logs.sh 查看日志。"
  fi
else
  echo "提示：当前系统未安装 curl，已跳过自动健康等待；后端首次启动约需 30~90 秒，若页面暂时打不开请稍后刷新或运行 ./logs.sh 查看日志。"
fi

echo "前端       http://127.0.0.1:6001/app"
echo "后端健康   http://127.0.0.1:6002/actuator/health"
echo "默认管理员 admin@doccanvas.com / DocCanvas123（首次登录后请修改密码）"
echo "停止服务   ./stop.sh"
echo "查看日志   ./logs.sh"
