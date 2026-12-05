#!/system/bin/sh
# =============================================================================
# PC 电脑模式外接触摸转发守护（keep_features v2.1）
# =============================================================================
#
# 背景：
#   ZUI 电脑模式下，InputReader 把外接 HDMI 触摸屏（ACDC TouchScreen）错误
#   关联到内置屏 display 0，触摸外接屏时事件全部落到平板自身屏幕。
#   该 ROM 的 IDC（touch.displayId）关联路径不可用（mapper 会被置为 DISABLED），
#   因此采用用户态转发：
#
#   本脚本（看门狗）
#     └─ app_process com.touchfwd.Main（转发服务，root）
#          ├─ 启动 touchgrab：EVIOCGRAB 独占 /dev/input/eventN，
#          │   阻断错误原生映射，并把原始 input_event 流写到 stdout；
#          ├─ 解析多点触控协议 B，生成 MotionEvent 注入到 HDMI 逻辑显示
#          │   （WM 通过 mirror clone 窗口把事件转发给 PC 桌面）；
#          └─ 启动时用 wm size 把 PC 桌面虚拟显示调整为 HDMI 分辨率（镜像 1:1）。
#
# 运行条件与生命周期：
#   - 仅在 PC 模式下运行；非 PC 模式只做 2 秒一次的模式轮询；
#   - 转发服务内部检测到 PC 模式关闭会自行 exit，本脚本随即回到轮询状态；
#   - 进程退出（exit）即关闭 grab fd，内核自动释放 EVIOCGRAB，原生触摸恢复；
#   - 服务异常退出（节点重枚举、grabber 异常等）→ 1 秒后重新拉起，
#     新一轮启动会重新解析 displayId/分辨率并扫描触摸节点。
# =============================================================================

MODDIR=${0%/*}                 # 脚本所在目录 = Magisk 模块目录
DEX="$MODDIR/touchfwd.dex"    # 转发服务（app_process 运行的 dex）
GRAB="$MODDIR/touchgrab"      # Go 静态二进制：grab + 原始事件转发
LOG=/data/local/tmp/touchfwd.log

log() {
  echo "$(date '+%m-%d %H:%M:%S') [watchdog] $*" >> "$LOG"
}

# 判断是否处于 PC 电脑模式。
# 两个来源取“或”，避免切换瞬间某一个值未同步：
#   - persist.sys.zui.pcmode：ZUI 进入/退出 PC 模式时置 1/0；
#   - Settings.System zui_pc_mode：设置界面里的实际开关。
in_pc_mode() {
  [ "$(getprop persist.sys.zui.pcmode)" = "1" ] && return 0
  [ "$(cmd settings get system zui_pc_mode 2>/dev/null)" = "1" ] && return 0
  return 1
}

# 确保二进制可执行（Magisk 模块文件默认可能没有 +x）。
chmod 755 "$GRAB" 2>/dev/null

log "watchdog start"
while true; do
  if in_pc_mode; then
    log "pc mode on, start forwarder"
    # 前台运行转发服务：
    #   - 本脚本据此感知服务退出并决定重启节奏（作为看门狗）；
    #   - TOUCHFWD_HELPER 告诉 Java 服务 grabber 的实际路径；
    #   - CLASSPATH 指向模块内的 dex；
    #   - --nice-name=touchfwd 便于 ps/pgrep 识别；
    #   - 服务自身把日志写入 touchfwd.log，stdout/stderr 丢弃避免重复。
    TOUCHFWD_HELPER="$GRAB" CLASSPATH="$DEX" \
      app_process /system/bin --nice-name=touchfwd com.touchfwd.Main >/dev/null 2>&1
    log "forwarder exited ($?), restart in 1s"
    sleep 1
  else
    # 非 PC 模式：不启动服务（原生触摸在普通模式下工作正常）。
    sleep 2
  fi
done
