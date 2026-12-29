#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$ROOT"

if ! command -v docker >/dev/null 2>&1; then
  echo "未找到 docker。" >&2
  exit 1
fi

if [ -f .env ]; then
  docker compose --env-file .env down
else
  docker compose down
fi
echo "Doc Canvas 已停止（数据卷保留）。"
