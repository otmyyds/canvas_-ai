#!/usr/bin/env bash
# Doc Canvas 本地轻量版启动脚本（Linux）
# 设计原则：只用包内自带的运行时，不依赖用户系统安装 curl 等工具；自动处理上次未关干净的残留进程。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"
cd "$ROOT"

load_config() {
  local file="$ROOT/config.env"
  [ -f "$file" ] || return 0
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
    case "$key" in
      *[!A-Za-z0-9_]*) continue ;;
    esac
    export "$key=$value"
  done < "$file"
}

load_config

DATA="$ROOT/data"
LOGS="$DATA/logs"
RUN="$DATA/run"
BACKEND_PID_FILE="$RUN/backend.pid"
FRONTEND_PID_FILE="$RUN/frontend.pid"
FRONTEND_PORT_FILE="$RUN/frontend.port"
BACKEND_PORT=6002

JAVA="$ROOT/runtime/jre/bin/java"
NODE="$ROOT/runtime/node/node"
JAR="$ROOT/app/doc-canvas.jar"
WEB="$ROOT/web"

if [ ! -x "$JAVA" ] || [ ! -x "$NODE" ] || [ ! -f "$JAR" ] || [ ! -f "$WEB/server.js" ]; then
  echo "============================================================"
  echo "程序文件不完整，无法启动。"
  echo "请不要在压缩包里直接双击运行，请先用 tar -xzf 完整解压后再运行本脚本。"
  echo "（检查路径：$ROOT）"
  echo "============================================================"
  exit 1
fi

mkdir -p "$DATA" "$LOGS" "$RUN"

export DOC_CANVAS_DATA_DIR="$DATA"
export HOSTNAME="127.0.0.1"

# JWT 密钥：持久化在 data/jwt.secret；若文件损坏或过短则自动重新生成
if [ -z "${JWT_SECRET:-}" ]; then
  secret_file="$DATA/jwt.secret"
  JWT_SECRET=""
  if [ -f "$secret_file" ]; then
    JWT_SECRET="$(tr -d ' \r\n' < "$secret_file" 2>/dev/null || true)"
  fi
  if [ "${#JWT_SECRET}" -lt 64 ]; then
    JWT_SECRET="$(head -c 32 /dev/urandom | od -An -tx1 | tr -d ' \n')"
    printf '%s' "$JWT_SECRET" > "$secret_file" || { echo "无法写入 $secret_file：请检查当前文件夹是否有写入权限（建议不要放在系统受保护目录）。"; exit 1; }
    chmod 600 "$secret_file" || true
  fi
  export JWT_SECRET
fi

# 判断指定 PID 是否存活且不是僵尸进程（纯 bash 读 /proc，零外部命令）
pid_alive() {
  local p="${1:-}" state=""
  [ -n "$p" ] || return 1
  [ -r "/proc/$p/stat" ] || return 1
  read -r _ _ state _ < "/proc/$p/stat" 2>/dev/null || return 1
  [ "$state" != "Z" ]
}

# 只认可执行文件属于当前包 runtime 目录的进程，绝不误杀别的软件或其他目录的同名程序
is_our_process() {
  local p="${1:-}" exe=""
  pid_alive "$p" || return 1
  exe="$(readlink -f "/proc/$p/exe" 2>/dev/null || true)"
  case "$exe" in
    "$ROOT/runtime/"*) return 0 ;;
    *) return 1 ;;
  esac
}

pid_from_file() {
  local file="$1" pid=""
  [ -f "$file" ] || return 1
  pid="$(head -n 1 "$file" 2>/dev/null | tr -dc '0-9' || true)"
  [ -n "$pid" ] || return 1
  printf '%s' "$pid"
}

stop_our_pid() {
  local pid="$1" n=0
  is_our_process "$pid" || return 0
  kill "$pid" 2>/dev/null || true
  while [ "$n" -lt 10 ] && is_our_process "$pid"; do
    sleep 0.5
    n=$((n + 1))
  done
  if is_our_process "$pid"; then
    kill -9 "$pid" 2>/dev/null || true
  fi
}

clean_our_leftovers() {
  local dir p
  for dir in /proc/[0-9]*; do
    [ -d "$dir" ] || continue
    p="${dir#/proc/}"
    if is_our_process "$p"; then
      stop_our_pid "$p"
    fi
  done
}

# HTTP 健康检查：使用包内自带 Node 发送请求，状态码 200~399（含跳转）均视为成功
http_ok() {
  "$NODE" -e 'const http=require("http");const req=http.get(process.argv[1],{timeout:3000},r=>{r.resume();process.exit(r.statusCode>=200&&r.statusCode<400?0:1)});req.on("timeout",()=>req.destroy());req.on("error",()=>process.exit(1));' "$1" >/dev/null 2>&1
}

port_in_use() {
  local port="$1" out
  out="$(ss -ltnH 2>/dev/null | awk -v p=":$port" '$4 ~ p"$" {found=1} END {print found ? "yes" : "no"}' || true)"
  if [ "$out" != "no" ]; then
    return 0
  fi
  out="$(ss -ltn 2>/dev/null | awk -v p=":$port" '$4 ~ p"$" {found=1} END {print found ? "yes" : "no"}' || true)"
  [ "$out" = "yes" ]
}

port_owner_pids() {
  local port="$1"
  ss -ltnp 2>/dev/null | awk -v p=":$port" '$4 ~ p"$" {print}' | sed -n 's/.*pid=\([0-9][0-9]*\).*/\1/p' | sort -u
}

process_name_of() {
  local pid="$1" comm=""
  if [ -r "/proc/$pid/comm" ]; then
    comm="$(head -n 1 "/proc/$pid/comm" 2>/dev/null || true)"
  fi
  printf '%s' "$comm"
}

# 打印中文可读的错误原因，避免普通用户直接面对大段 Java 堆栈
print_failure_reason() {
  local label="$1" logfile="$2" content=""
  echo "============================================================"
  echo "$label"
  if [ -f "$logfile" ]; then
    content="$(tail -n 200 "$logfile" 2>/dev/null || true)"
    case "$content" in
      *"already in use"*|*"BindException"*) echo "原因：端口被其他程序占用。" ;;
    esac
    case "$content" in
      *JWT_SECRET*) echo "原因：登录密钥初始化失败，请检查 data 文件夹权限。" ;;
    esac
    case "$content" in
      *AccessDeniedException*|*"Permission denied"*) echo "原因：没有文件夹写入权限，请勿将程序放在需要管理员权限的系统目录中。" ;;
    esac
    case "$content" in
      *"database is locked"*|*SQLITE_BUSY*|*SqliteBusy*) echo "原因：本地数据库正被另一个运行中的实例占用，请先运行 ./stop.sh 再重试。" ;;
    esac
    case "$content" in
      *"No space left"*) echo "原因：磁盘剩余空间不足。" ;;
    esac
    echo "日志末尾片段（$logfile）："
    tail -n 15 "$logfile" 2>/dev/null || true
  fi
  echo "提示：你的画布数据保存在 $DATA 文件夹里，没有丢失。"
  echo "如果无法解决，可把整个 data/logs 目录发给开发者协助排查。"
  echo "============================================================"
}

# 1. 已在正常运行时直接复用（校验 PID 确实属于本包运行时，避免 PID 被系统复用导致误判）
old_bp="$(pid_from_file "$BACKEND_PID_FILE" || true)"
old_fp="$(pid_from_file "$FRONTEND_PID_FILE" || true)"
ui_port="${FRONTEND_PORT:-6001}"
if [ -f "$FRONTEND_PORT_FILE" ]; then
  saved_port="$(tr -dc '0-9' < "$FRONTEND_PORT_FILE" 2>/dev/null || true)"
  case "$saved_port" in ''|*[!0-9]*) ;; *) ui_port="$saved_port" ;; esac
fi
ui_port="${ui_port:-6001}"
case "$ui_port" in ''|*[!0-9]*) ui_port=6001 ;; esac

if { [ -n "$old_bp" ] && is_our_process "$old_bp"; } || { [ -n "$old_fp" ] && is_our_process "$old_fp"; }; then
  echo "Doc Canvas 已经在运行中。"
  echo "访问地址：http://localhost:$ui_port"
  echo "如果页面尚未加载完成，请稍等几十秒再刷新浏览器；如需重启请先运行 ./stop.sh。"
  if [ -n "${DISPLAY:-}" ] || [ -n "${WAYLAND_DISPLAY:-}" ]; then
    if command -v xdg-open >/dev/null 2>&1; then
      xdg-open "http://127.0.0.1:$ui_port" >/dev/null 2>&1 || true
    fi
  fi
  exit 0
fi

# PID 文件残留但进程已不在：清理陈旧 PID 文件
rm -f "$BACKEND_PID_FILE" "$FRONTEND_PID_FILE"

# 2. 后端端口 6002：只自动清理本包残留进程；被外部软件占用则明确报出软件名（方案 1）
if port_in_use "$BACKEND_PORT"; then
  owners="$(port_owner_pids "$BACKEND_PORT")"
  cleaned=false
  for op in $owners; do
    if is_our_process "$op"; then
      stop_our_pid "$op"
      cleaned=true
    fi
  done
  if [ "$cleaned" = true ]; then
    for _ in 1 2 3 4 5 6 7 8 9 10; do
      port_in_use "$BACKEND_PORT" || break
      sleep 0.5
    done
  fi
  if port_in_use "$BACKEND_PORT"; then
    owners="$(port_owner_pids "$BACKEND_PORT")"
    echo "============================================================"
    echo "无法启动：后端所需端口 6002 已被其他软件占用。"
    if [ -n "$owners" ]; then
      for op in $owners; do
        pname="$(process_name_of "$op")"
        echo "  占用进程：${pname:-未知}（PID：$op）"
      done
    else
      echo "  （占用者可能是其他用户启动的系统服务）"
    fi
    echo "处理方法：请先关闭上述软件（或联系管理员关闭对应服务），再重新运行 ./start.sh。"
    echo "为什么一定要 6002：轻量版前端默认连接 6002 端口，固定该端口可避免普通用户配置错误。"
    echo "============================================================"
    exit 1
  fi
fi

# 3. 前端端口自动避让：优先使用配置的 FRONTEND_PORT（默认 6001），被外部程序占用时自动顺延
pref_port="${FRONTEND_PORT:-6001}"
case "$pref_port" in ''|*[!0-9]*) pref_port=6001 ;; esac
CHOSEN_FRONTEND_PORT=""
candidate="$pref_port"
limit=$((pref_port + 30))
while [ "$candidate" -le "$limit" ]; do
  if [ "$candidate" -ne "$BACKEND_PORT" ]; then
    if port_in_use "$candidate"; then
      owners="$(port_owner_pids "$candidate")"
      only_ours=true
      if [ -z "$owners" ]; then
        only_ours=false
      fi
      for op in $owners; do
        if ! is_our_process "$op"; then
          only_ours=false
        fi
      done
      if [ "$only_ours" = true ]; then
        for op in $owners; do stop_our_pid "$op"; done
        for _ in 1 2 3 4 5 6 7 8 9 10; do
          port_in_use "$candidate" || break
          sleep 0.5
        done
      fi
    fi
    if ! port_in_use "$candidate"; then
      CHOSEN_FRONTEND_PORT="$candidate"
      break
    fi
  fi
  candidate=$((candidate + 1))
done

if [ -z "$CHOSEN_FRONTEND_PORT" ]; then
  echo "未找到可用的前端端口（尝试范围 $pref_port~$limit），请关闭部分软件后重试。"
  exit 1
fi

if [ "$CHOSEN_FRONTEND_PORT" != "$pref_port" ]; then
  echo "提示：默认前端端口 $pref_port 正被其他软件使用，已自动改用 $CHOSEN_FRONTEND_PORT（启动完成后会自动打开正确地址）。"
fi

export FRONTEND_PORT="$CHOSEN_FRONTEND_PORT"
export PORT="$FRONTEND_PORT"
printf '%s' "$FRONTEND_PORT" > "$FRONTEND_PORT_FILE"
BACKEND_URL="http://127.0.0.1:${BACKEND_PORT}"
FRONTEND_URL="http://127.0.0.1:${FRONTEND_PORT}"

echo "正在启动 Doc Canvas..."
echo "（首次启动或电脑配置较低时可能需要 1~2 分钟，进度正常会自动打开浏览器；此终端窗口在启动完成后即可关闭）"

nohup "$JAVA" -Xms256m -Xmx640m -Djava.awt.headless=true -Dfile.encoding=UTF-8 \
  -jar "$JAR" \
  --spring.profiles.active=lite \
  --server.port="$BACKEND_PORT" \
  "--app.cors.allowed-origins[0]=http://127.0.0.1:${FRONTEND_PORT}" \
  "--app.cors.allowed-origins[1]=http://localhost:${FRONTEND_PORT}" \
  >> "$LOGS/backend.log" 2>&1 < /dev/null &
echo $! > "$BACKEND_PID_FILE"
BACKEND_LAUNCH_PID="$!"

(
  cd "$WEB" || exit 1
  nohup "$NODE" "$WEB/server.js" >> "$LOGS/frontend.log" 2>&1 < /dev/null &
  echo $! > "$FRONTEND_PID_FILE"
)

cleanup_on_failure() {
  clean_our_leftovers
  rm -f "$BACKEND_PID_FILE" "$FRONTEND_PID_FILE"
}

# 后端健康检查：最长等 180 秒；若进程中途退出立即报错，不空等
ready=false
last_report=0
while [ "$SECONDS" -lt 180 ]; do
  if http_ok "$BACKEND_URL/actuator/health"; then
    ready=true
    break
  fi
  if ! pid_alive "$BACKEND_LAUNCH_PID"; then
    echo "检测到后端进程启动后提前退出，正在读取原因..."
    break
  fi
  if [ $((SECONDS - last_report)) -ge 5 ] && [ "$SECONDS" -ge 5 ]; then
    echo "正在等待后端服务启动，已等待 ${SECONDS} 秒..."
    last_report="$SECONDS"
  fi
  sleep 1
done

if [ "$ready" != true ]; then
  print_failure_reason "后端启动失败" "$LOGS/backend.log"
  cleanup_on_failure
  exit 1
fi

echo "后端已就绪，正在确认前端页面..."
front_ready=false
last_report="$SECONDS"
while [ $((SECONDS - last_report)) -lt 60 ]; do
  if http_ok "$FRONTEND_URL"; then
    front_ready=true
    break
  fi
  fp="$(pid_from_file "$FRONTEND_PID_FILE" || true)"
  if [ -n "$fp" ] && ! pid_alive "$fp"; then
    echo "检测到前端进程启动后提前退出。"
    break
  fi
  sleep 1
done

if [ "$front_ready" != true ]; then
  print_failure_reason "前端启动失败" "$LOGS/frontend.log"
  cleanup_on_failure
  exit 1
fi

if [ -n "${DISPLAY:-}" ] || [ -n "${WAYLAND_DISPLAY:-}" ]; then
  if command -v xdg-open >/dev/null 2>&1; then
    xdg-open "$FRONTEND_URL" >/dev/null 2>&1 || true
  fi
fi

echo "============================================================"
echo "启动完成！请在浏览器访问：http://localhost:${FRONTEND_PORT}"
echo "首次进入会进入创建本地管理员页面，按提示操作即可。"
echo "数据目录：$DATA"
echo "关闭程序请运行：./stop.sh（直接关闭本终端窗口不会停止后台服务）"
echo "============================================================"
exit 0