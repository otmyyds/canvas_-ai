#!/usr/bin/env bash
# Doc Canvas 本地轻量版停止脚本（Linux）：只停止本包 runtime 下的进程，不误伤其他软件
set -u

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"
RUN="$ROOT/data/run"

pid_alive() {
  local p="${1:-}" state=""
  [ -n "$p" ] || return 1
  [ -r "/proc/$p/stat" ] || return 1
  read -r _ _ state _ < "/proc/$p/stat" 2>/dev/null || return 1
  [ "$state" != "Z" ]
}

is_our_process() {
  local p="${1:-}" exe=""
  pid_alive "$p" || return 1
  exe="$(readlink -f "/proc/$p/exe" 2>/dev/null || true)"
  case "$exe" in
    "$ROOT/runtime/"*) return 0 ;;
    *) return 1 ;;
  esac
}

stop_pid() {
  local pid="$1" n=0
  is_our_process "$pid" || return 0
  kill "$pid" 2>/dev/null || true
  while [ "$n" -lt 12 ] && is_our_process "$pid"; do
    sleep 0.5
    n=$((n + 1))
  done
  if is_our_process "$pid"; then
    kill -9 "$pid" 2>/dev/null || true
  fi
}

for file in "$RUN/backend.pid" "$RUN/frontend.pid"; do
  if [ -f "$file" ]; then
    pid="$(head -n 1 "$file" 2>/dev/null | tr -dc '0-9' || true)"
    if [ -n "$pid" ] && is_our_process "$pid"; then
      stop_pid "$pid"
    fi
    rm -f "$file"
  fi
done

# 兜底清理 PID 文件丢失后的本包残留（包括改名后的 next-server 进程）
for dir in /proc/[0-9]*; do
  [ -d "$dir" ] || continue
  p="${dir#/proc/}"
  if is_our_process "$p"; then
    stop_pid "$p"
  fi
done

# 停后复查：若仍有本包或回收站遗留孤儿进程占着端口，明确告知而不谎报完全干净
saved_port=""
[ -f "$RUN/frontend.port" ] && saved_port="$(tr -dc '0-9' < "$RUN/frontend.port" 2>/dev/null || true)"
case "$saved_port" in ''|*[!0-9]*) saved_port=6001 ;; esac
rm -f "$RUN/frontend.port"

leftover_info=""
for port in 6002 "$saved_port"; do
  for line in $(ss -ltnp 2>/dev/null | awk -v p=":$port" '$4 ~ p"$" {print}' | sed -n 's/.*pid=\([0-9][0-9]*\).*/\1/p' | sort -u); do
    if [ -n "$line" ] && pid_alive "$line"; then
      ep="$(readlink "/proc/$line/exe" 2>/dev/null || true)"
      case "$ep" in
        *runtime/node/node*|*runtime/jre/bin/java*)
          leftover_info="$leftover_info\n  端口 $port 仍被进程 PID=$line（路径：${ep}）占用，可执行：kill $line"
          ;;
      esac
    fi
  done
done

if [ -n "$leftover_info" ]; then
  echo "Doc Canvas 本实例已停止。但检测到以下遗留进程仍占用端口（可能来自已删除/移动的旧解压目录）："
  printf '%b\n' "$leftover_info"
  echo "执行上述 kill 命令后即可释放端口。"
else
  echo "Doc Canvas 已停止。"
fi