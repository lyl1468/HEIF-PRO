#!/bin/bash
# Realme Q3 真机测试流程：配对/重连、状态检查、安装冒烟测试
# 用法：
#   tools/realme_adb.sh pair <配对页IP:端口> <6位配对码> [无线调试主页IP:端口]
#   tools/realme_adb.sh connect [IP:端口]
#   tools/realme_adb.sh usb-wireless   # 插 USB 一次，切无线 adb 5555（最稳）
#   tools/realme_adb.sh status
#   tools/realme_adb.sh test [APK路径]
set -u
ADB="${ADB:-/Users/lee/Library/Android/sdk/platform-tools/adb}"
PROJECT_DIR="$(cd "$(dirname "$0")/../.." && pwd)"
REALME_IP="${REALME_IP:-192.168.31.249}"

die() { echo "错误：$*" >&2; exit 1; }

discover() {
  local services pref
  services="$("$ADB" mdns services 2>/dev/null)"
  # 优先固定的 5555 端口（不随无线调试端口变化）
  pref="$(printf '%s\n' "$services" | awk -v ip="$REALME_IP" '$3 ~ ("^" ip ":5555$") { print $3; exit }')"
  if [ -n "$pref" ]; then echo "$pref"; return 0; fi
  printf '%s\n' "$services" | awk -v ip="$REALME_IP" -v oppo="192.168.31.181" '
    /_adb\._tcp|_adb-tls-connect\._tcp/ {
      for (i = 1; i <= NF; i++) {
        if ($i ~ /^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+:[0-9]+$/) {
          if ($i ~ ("^" ip ":")) { print $i; exit }
          if ($i !~ ("^" oppo ":") && first == "") first = $i
        }
      }
    } END { if (first != "") print first }' | head -1
}

realme_serial() {
  "$ADB" devices -l 2>/dev/null | awk -v ip="$REALME_IP" '
    NR > 1 && $2 != "" {
      if ($1 ~ ("^" ip ":")) { print $1; exit }
      if ($0 ~ /model:RMX/ || $0 ~ /model:realme/ || $0 ~ /device:RMX/) { print $1; exit }
    }'
}

state_of() {
  "$ADB" -s "$1" get-state 2>/dev/null | tr -d "\r"
}

connect_serial() {
  local target="$1" tries="${2:-1}" i=1 out=""
  [ -n "$target" ] || die "未发现 Realme 无线调试地址；请先开启 Realme「无线调试」，或指定 IP:端口"
  "$ADB" disconnect "$target" >/dev/null 2>&1 || true
  while [ "$i" -le "$tries" ]; do
    out="$("$ADB" connect "$target" 2>&1)"
    case "$out" in
      *connected*) break ;;
    esac
    sleep 1
    i=$((i + 1))
  done
  echo "$out"
  case "$out" in
    *connected*) ;;
    *) "$ADB" disconnect "$target" >/dev/null 2>&1 || true
       die "连接 $target 失败：若提示 failed to connect，通常是无配对/配对码过期，请重新执行 pair" ;;
  esac
  sleep 1
  local st
  st="$(state_of "$target")"
  if [ "$st" = "unauthorized" ]; then
    echo "Realme 弹出「允许无线调试」时请点允许，等待 3 秒…"
    sleep 3
    st="$(state_of "$target")"
  fi
  if [ "$st" != "device" ]; then
    "$ADB" disconnect "$target" >/dev/null 2>&1 || true
    die "设备状态为 ${st:-未知}，不是 device；请在 Realme 上确认无线调试授权/解锁屏幕后重试"
  fi
  echo "$target" > /tmp/.heifpro_realme_serial
  echo "已连接 Realme：$target"
}

cmd_pair() {
  local pair_addr="${1:-}" code="${2:-}" connect_addr="${3:-}"
  [ -n "$pair_addr" ] && [ -n "$code" ] || die "用法：realme_adb.sh pair <配对页IP:端口> <6位配对码> [无线调试主页IP:端口]"
  "$ADB" pair "$pair_addr" "$code" || die "配对失败：确认配对码未过期、手机与 Mac 同一 Wi-Fi、配对对话框保持打开"
  if [ -z "$connect_addr" ]; then
    for _ in 1 2 3 4 5; do
      connect_addr="$(discover)"
      [ -n "$connect_addr" ] && break
      sleep 1
    done
  fi
  [ -n "$connect_addr" ] || die "配对成功，但未发现无线调试连接端口；请把 Realme「无线调试」主页上的 IP 地址和端口发给我，再执行 connect"
  connect_serial "$connect_addr"
  cmd_status
}


cmd_usb_wireless() {
  local usb
  usb="$("$ADB" devices -l 2>/dev/null | awk 'NR > 1 && $2 == "device" && ($0 ~ /model:RMX/ || $0 ~ /model:realme/) { print $1; exit }')"
  [ -n "$usb" ] || die "未发现 USB 连接的 Realme（请插数据线并允许 USB 调试）"
  local ip
  ip="$("$ADB" -s "$usb" shell "ip route get 8.8.8.8 2>/dev/null | head -1" | awk '{for(i=1;i<=NF;i++) if($i=="src"){print $(i+1); exit}}' | tr -d '\r')"
  [ -n "$ip" ] || die "读不到 Realme 的 Wi-Fi IP，请确认手机已连 Wi-Fi"
  "$ADB" -s "$usb" tcpip 5555 || die "adb tcpip 5555 失败"
  sleep 2
  connect_serial "$ip:5555" 12
  cmd_status
}

cmd_connect() {
  local target="${1:-}"
  if [ -z "$target" ]; then
    for _ in 1 2 3; do target="$(discover)"; [ -n "$target" ] && break; sleep 1; done
  fi
  connect_serial "$target"
  cmd_status
}

SERIAL=""
require_realme() {
  local serial="${REALME_SERIAL:-}"
  [ -n "$serial" ] || serial="$(cat /tmp/.heifpro_realme_serial 2>/dev/null || true)"
  if [ -z "$serial" ] || [ "$(state_of "$serial")" != "device" ]; then
    serial="$(realme_serial)"
  fi
  if [ -z "$serial" ] || [ "$(state_of "$serial")" != "device" ]; then
    die "Realme 不在线，先执行：tools/realme_adb.sh connect（若从未配对，先用 pair）"
  fi
  SERIAL="$serial"
}

cmd_status() {
  require_realme
  local s="$SERIAL"
  echo "serial=$s"
  echo "model=$("$ADB" -s "$s" shell getprop ro.product.model | tr -d '\r')"
  echo "android=$("$ADB" -s "$s" shell getprop ro.build.version.release | tr -d '\r')"
  echo "size=$("$ADB" -s "$s" shell wm size | tr -d '\r')"
  echo "density=$("$ADB" -s "$s" shell wm density | tr -d '\r')"
  echo "battery=$("$ADB" -s "$s" shell dumpsys battery | grep -E 'level:' | head -1 | tr -d '\r')"
}

cmd_test() {
  require_realme
  local s="$SERIAL"
  local apk="${1:-$PROJECT_DIR/源代码/app/build/outputs/apk/release/app-release.apk}"
  [ -f "$apk" ] || die "APK 不存在：$apk"
  local stamp outdir
  stamp="$(date +%Y%m%d_%H%M%S)"
  outdir="$PROJECT_DIR/滤镜评测/realme_$stamp"
  mkdir -p "$outdir"
  echo "安装 $apk"
  "$ADB" -s "$s" install -r "$apk" >/dev/null || die "APK 安装失败"
  "$ADB" -s "$s" logcat -c || true
  # 唤醒并上滑解开无密码锁屏；连续尝试两次，避免截到黑屏
  local wake_try=1
  while [ "$wake_try" -le 2 ]; do
    "$ADB" -s "$s" shell input keyevent KEYCODE_WAKEUP || true
    sleep 0.6
    "$ADB" -s "$s" shell input swipe 540 2000 540 500 300 || true
    sleep 1
    if "$ADB" -s "$s" shell "dumpsys power | grep -q 'mWakefulness=Awake'" 2>/dev/null; then break; fi
    wake_try=$((wake_try + 1))
  done
  # 准备标准测试图（DJI HDR JPG）
  local dji
  dji="$(find "$PROJECT_DIR/大疆jpg+hdr测试用图" -maxdepth 1 -type f -iname '*.jpg' 2>/dev/null | head -1)"
  if [ -n "$dji" ]; then
    "$ADB" -s "$s" shell mkdir -p /sdcard/Download/HEIFPRO_TEST || true
    "$ADB" -s "$s" push "$dji" /sdcard/Download/HEIFPRO_TEST/dji_test.jpg >/dev/null || true
  fi
  local photo="/sdcard/Download/HEIFPRO_TEST/dji_test.jpg"
  "$ADB" -s "$s" shell am force-stop com.heifviewer || true
  "$ADB" -s "$s" shell "am start -n com.heifviewer/.ui.viewer.ViewerActivity --esal uris 'file://$photo' --esal names 'dji_test.jpg'" >/dev/null || die "启动查看器失败"
  sleep 2
  "$ADB" -s "$s" exec-out screencap -p > "$outdir/01_viewer.png"
  # 进入编辑（Realme 1080x2400 比例坐标，可用环境变量覆盖）
  local ex="${EDIT_X:-611}" ey="${EDIT_Y:-2310}"
  "$ADB" -s "$s" shell input tap "$ex" "$ey" || true
  sleep 1.5
  "$ADB" -s "$s" exec-out screencap -p > "$outdir/02_edit.png"
  # 双指放大回归（若存在测试 jar）
  local pjar="$PROJECT_DIR/源代码/tools/pinch_test.jar"
  [ -f "$pjar" ] || pjar="/tmp/uitest/pinch_test.jar"
  if [ -f "$pjar" ]; then
    "$ADB" -s "$s" push "$pjar" /data/local/tmp/pinch_test.jar >/dev/null 2>&1 || true
    "$ADB" -s "$s" shell "/system/bin/uiautomator runtest /data/local/tmp/pinch_test.jar -c com.test.PinchUiTest -e cx 540 -e cy 1200 -e a 60 -e b 420" >/dev/null 2>&1 || true
    sleep 1.5
    "$ADB" -s "$s" exec-out screencap -p > "$outdir/03_zoom.png"
  fi
  "$ADB" -s "$s" logcat -d -b crash -t 300 2>/dev/null | grep -A25 -E 'FATAL EXCEPTION|Process: com.heifviewer' > "$outdir/crash.txt" || true
  echo "完成：$outdir"
  ls -1 "$outdir"
}

case "${1:-}" in
  pair) shift; cmd_pair "$@" ;;
  connect) shift; cmd_connect "$@" ;;
  usb-wireless) cmd_usb_wireless ;;
  status) cmd_status ;;
  test) shift; cmd_test "$@" ;;
  *) sed -n '2,9p' "$0" ;;
esac
