#!/usr/bin/env bash
# 构建完整 AI 版 Linux Docker 发布包；默认重新构建，设置 SKIP_BUILD=1 可复用已构建产物
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DIST="$ROOT/dist"
PACKAGE="$DIST/DocCanvas-Docker-Linux"
ARCHIVE="$DIST/DocCanvas-Docker-Linux.tar.gz"

echo "=== 构建 Doc Canvas 完整 AI 版 Docker 发布包 ==="
echo "项目目录：$ROOT"

if [ "${SKIP_BUILD:-0}" != "1" ]; then
  echo "[1/4] 构建后端 jar..."
  mvn -f "$ROOT/backend/pom.xml" package -DskipTests
  echo "[2/4] 构建前端..."
  if [ ! -d "$ROOT/frontend/node_modules" ]; then
    npm --prefix "$ROOT/frontend" ci
  fi
  NEXT_PUBLIC_API_BASE="http://localhost:6002" npm --prefix "$ROOT/frontend" run build
fi

BACKEND_JAR="$(find "$ROOT/backend/target" -maxdepth 1 -name 'doc-canvas-*.jar' ! -name '*.original' | sort | tail -n 1)"
STANDALONE="$ROOT/frontend/.next/standalone"
[ -n "$BACKEND_JAR" ] && [ -f "$BACKEND_JAR" ] || { echo "找不到后端 jar，请先构建后端"; exit 1; }
[ -f "$STANDALONE/server.js" ] || { echo "找不到 Next standalone 构建产物，请先构建前端"; exit 1; }

echo "[3/4] 组装 Docker 包..."
rm -rf "$PACKAGE" "$ARCHIVE"
mkdir -p "$PACKAGE/backend" "$PACKAGE/frontend"
cp "$BACKEND_JAR" "$PACKAGE/backend/app.jar"
cp -a "$STANDALONE"/. "$PACKAGE/frontend/"
mkdir -p "$PACKAGE/frontend/.next/static"
cp -a "$ROOT/frontend/.next/static"/. "$PACKAGE/frontend/.next/static/"

cp "$ROOT/scripts/docker-linux/backend.Dockerfile" "$PACKAGE/backend/Dockerfile"
cp "$ROOT/scripts/docker-linux/frontend.Dockerfile" "$PACKAGE/frontend/Dockerfile"
cp "$ROOT/scripts/docker-linux/docker-compose.yml" "$PACKAGE/docker-compose.yml"
cp "$ROOT/scripts/docker-linux/config.env" "$PACKAGE/config.env"
cp "$ROOT/scripts/docker-linux/start.sh" "$PACKAGE/start.sh"
cp "$ROOT/scripts/docker-linux/stop.sh" "$PACKAGE/stop.sh"
cp "$ROOT/scripts/docker-linux/logs.sh" "$PACKAGE/logs.sh"
cp "$ROOT/scripts/docker-linux/使用说明.txt" "$PACKAGE/使用说明.txt"
cp "$ROOT/LICENSE" "$PACKAGE/LICENSE"
chmod +x "$PACKAGE"/*.sh

VERSION="$(git -C "$ROOT" rev-parse --short HEAD 2>/dev/null || echo unknown)"
{
  echo "Doc Canvas Docker Linux"
  echo "version: 1.0.0"
  echo "commit: $VERSION"
  echo "build: $(date '+%Y-%m-%d %H:%M:%S')"
} >"$PACKAGE/version.txt"

echo "[4/4] 生成 tar.gz..."
tar -czf "$ARCHIVE" -C "$DIST" "DocCanvas-Docker-Linux"
echo "构建完成：$ARCHIVE"
