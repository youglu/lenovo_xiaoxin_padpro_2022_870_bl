#!/system/bin/sh
# 外接触摸唤醒守护进程
# 屏幕熄灭时，触摸外接触摸屏 -> 注入 KEYCODE_WAKEUP 亮屏
# 用法: wake_on_touch.sh [设备名匹配关键字，默认 TouchScreen]
MATCH="${1:-TouchScreen}"
LOG=/data/local/tmp/wake_on_touch.log

log() {
  echo "$(date '+%m-%d %H:%M:%S') $*" >> "$LOG"
}

# 在 getevent -pl 输出中查找：名称匹配且具备多点触摸能力的 event 节点
find_node() {
  getevent -pl 2>/dev/null | awk -v pat="$MATCH" '
    function check() {
      if (name_ok && has_mt) { print node; found = 1; exit }
    }
    /^add device/ { check(); node = $4; name_ok = 0; has_mt = 0; next }
    /name:/ { name_ok = index(tolower($0), tolower(pat)) > 0 }
    /ABS_MT_POSITION_X/ { has_mt = 1 }
    END { if (!found) check() }
  '
}

# 直接使能所有 USB 设备的 wakeup，并禁止 autosuspend。
# 旧实现用 readlink -f 沿 sysfs 链使能，但该机型上 readlink -f 解析 sysfs 符号链接会返回空，
# 导致外接屏 USB 端口 wakeup 一直是 disabled，系统睡死后触摸无法唤醒。
enable_usb_wakeup() {
  for w in /sys/bus/usb/devices/*/power/wakeup; do
    [ -e "$w" ] && echo enabled > "$w" 2>/dev/null
  done
  for c in /sys/bus/usb/devices/*/power/control; do
    [ -e "$c" ] && echo on > "$c" 2>/dev/null
  done
}

screen_awake() {
  dumpsys power 2>/dev/null | grep -q "mWakefulness=Awake"
}

# 周期性重设 USB wakeup（USB 角色切换/重枚举会把 wakeup 重置为 disabled）
(
  while true; do
    enable_usb_wakeup
    sleep 30
  done
) &

log "启动 (v2.0)"

while true; do
  NODE=$(find_node)
  if [ -z "$NODE" ]; then
    sleep 5
    continue
  fi
  log "监听 $NODE"
  enable_usb_wakeup

  # 节点失效快速检测：扩展坞重枚举后 getevent 会卡在已删除的节点上空转且不退出，
  # 每秒检查其 fd，一旦出现 (deleted) 立即杀掉，主循环随即重新扫描到新节点
  (
    while true; do
      for p in $(pgrep -f "getevent -l $NODE" 2>/dev/null); do
        if ls -l /proc/$p/fd 2>/dev/null | grep -q '(deleted)'; then
          kill -9 "$p" 2>/dev/null
        fi
      done
      sleep 1
    done
  ) &
  WATCH_PID=$!

  # timeout 兜底，防止任何未预期情况导致监听永久挂死
  timeout -s KILL 300 getevent -l "$NODE" 2>/dev/null | while read -r line; do
    case "$line" in
      *BTN_TOUCH*DOWN*)
        ;;
      *ABS_MT_TRACKING_ID*)
        case "$line" in *ffffffff*) continue ;; esac
        ;;
      *)
        continue
        ;;
    esac
    screen_awake && continue
    log "触摸唤醒 ($NODE)"
    input keyevent 224
    sleep 1
    wm dismiss-keyguard
    sleep 2
  done

  kill -9 "$WATCH_PID" 2>/dev/null
  log "$NODE 监听结束，重建"
  sleep 1
done
