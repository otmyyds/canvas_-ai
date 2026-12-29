#!/usr/bin/env bash
# 打包自检：对组装好的包目录执行真实 启动 -> 接口与页面验证 -> 停止 -> 确认进程与端口清理
set -uo pipefail

PACKAGE="${1:-}"
if [ -z "$PACKAGE" ] || [ ! -f "$PACKAGE/start.sh" ]; then
  echo "用法：$0 <已组装的包目录>" >&2
  exit 2
fi
PACKAGE="$(cd "$PACKAGE" && pwd -P)"
cd "$PACKAGE"
chmod +x "$PACKAGE"/*.sh

node_http() {
  "$PACKAGE/runtime/node/node" -e 'const http=require("http");const req=http.get(process.argv[1],{timeout:5000},r=>{r.resume();process.exit(r.statusCode>=200&&r.statusCode<400?0:1)});req.on("timeout",()=>req.destroy());req.on("error",()=>process.exit(1));' "$1"
}

port_busy() {
  [ "$(ss -ltnH 2>/dev/null | awk -v p=":$1" '$4 ~ p"$" {f=1} END{print f?"yes":"no"}')" = "yes" ]
}

cleanup() {
  "$PACKAGE/stop.sh" >/dev/null 2>&1 || true
}
trap cleanup EXIT

if port_busy 6002; then
  echo "打包自检失败：构建机 6002 端口当前已被占用，请先释放 6002 再自检。" >&2
  exit 1
fi

echo "=== 打包自检：运行 $PACKAGE/start.sh ==="
if ! "$PACKAGE/start.sh"; then
  echo "打包自检失败：start.sh 返回非零退出码" >&2
  exit 1
fi

if ! node_http "http://127.0.0.1:6002/actuator/health"; then
  echo "打包自检失败：后端健康检查未返回 200" >&2
  exit 1
fi
if ! node_http "http://127.0.0.1:6002/api/meta"; then
  echo "打包自检失败：/api/meta 未返回 200" >&2
  exit 1
fi
ui_port=6001
if [ -f "$PACKAGE/data/run/frontend.port" ]; then
  ui_port="$(tr -dc '0-9' < "$PACKAGE/data/run/frontend.port")"
fi
if ! node_http "http://127.0.0.1:${ui_port:-6001}"; then
  echo "打包自检失败：前端页面未返回 200" >&2
  exit 1
fi

cleanup
sleep 2
if port_busy 6002 || port_busy "${ui_port:-6001}"; then
  echo "打包自检失败：stop.sh 后端口 6002 或前端端口仍在监听，进程未被正确清理" >&2
  exit 1
fi

trap - EXIT
echo "=== 打包自检通过：启动、接口、页面与停止清理全部正常 ==="
exit 0