#!/system/bin/sh
# PC 模式外接触摸转发守护
#
# 背景：ZUI PC 模式下 InputReader 把外接 HDMI 触摸屏（ACDC TouchScreen）错误映射到
# 内置屏（display 0），导致在电脑模式中触摸外接屏无响应。
#
# 本脚本仅在 PC 模式下拉起 app_process 转发服务：
#   1) touchgrab（native）用 EVIOCGRAB 独占触摸节点，阻断错误的原生映射，
#      并把原始 input_event 流转发到 stdout；
#   2) 转发服务读取事件流，转换为 HDMI 显示坐标后，通过 InputManager
#      注入到 HDMI 逻辑显示（窗口管理器通过 mirror clone 窗口转发到 PC 桌面）。
#
# 非 PC 模式不运行；进程退出时 grab 由内核自动释放，原生触摸立即恢复。
MODDIR=${0%/*}
DEX="$MODDIR/touchfwd.dex"
GRAB="$MODDIR/touchgrab"
LOG=/data/local/tmp/touchfwd.log

log() {
  echo "$(date '+%m-%d %H:%M:%S') [watchdog] $*" >> "$LOG"
}

in_pc_mode() {
  [ "$(getprop persist.sys.zui.pcmode)" = "1" ] && return 0
  [ "$(cmd settings get system zui_pc_mode 2>/dev/null)" = "1" ] && return 0
  return 1
}

chmod 755 "$GRAB" 2>/dev/null

log "watchdog start"
while true; do
  if in_pc_mode; then
    log "pc mode on, start forwarder"
    TOUCHFWD_HELPER="$GRAB" CLASSPATH="$DEX" \
      app_process /system/bin --nice-name=touchfwd com.touchfwd.Main >/dev/null 2>&1
    log "forwarder exited ($?), restart in 1s"
    sleep 1
  else
    sleep 2
  fi
done
