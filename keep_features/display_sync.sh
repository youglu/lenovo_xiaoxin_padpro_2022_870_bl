#!/system/bin/sh
# 固定横屏守护：内置屏与外接 HDMI 屏都锁定横屏（rotation 0）
# 修复镜像投屏方向错位（系统镜像旋转 bug），车载中控场景固定横屏
LOG=/data/local/tmp/display_sync.log

log() {
  echo "$(date '+%m-%d %H:%M:%S') $*" >> "$LOG"
}

get_rot() {
  echo "$1" | grep -o 'rotation [0-9]' | head -1 | grep -o '[0-9]'
}

while true; do
  OUT=$(cmd display get-displays 2>/dev/null)
  INNER_ROT=$(get_rot "$(echo "$OUT" | grep 'Display id 0:' | head -1)")
  if [ -n "$INNER_ROT" ] && [ "$INNER_ROT" != "0" ]; then
    wm user-rotation lock 0
    log "内置屏锁定横屏 (原 rotation $INNER_ROT)"
  fi
  HDMI_LINE=$(echo "$OUT" | grep 'HDMI 屏幕' | head -1)
  if [ -n "$HDMI_LINE" ]; then
    HDMI_ID=$(echo "$HDMI_LINE" | grep -o 'Display id [0-9]*' | head -1 | sed 's/Display id //')
    HDMI_ROT=$(get_rot "$HDMI_LINE")
    if [ -n "$HDMI_ROT" ] && [ "$HDMI_ROT" != "0" ]; then
      wm user-rotation -d "$HDMI_ID" lock 0
      log "外接屏 $HDMI_ID 锁定横屏 (原 rotation $HDMI_ROT)"
    fi
  fi
  sleep 2
done
