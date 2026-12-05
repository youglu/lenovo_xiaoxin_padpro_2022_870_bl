#!/system/bin/sh
# Magisk late_start service：等待系统启动完成后恢复关键设置
MODDIR=${0%/*}
until [ "$(getprop sys.boot_completed)" = "1" ]; do sleep 2; done
sleep 5

# 1. 保持锁屏禁用（扩展坞外接触摸屏场景，防止系统更新/ZUI 重置后锁屏恢复）
settings put secure lockscreen.disabled 1
locksettings set-disabled true
wm dismiss-keyguard

# 2. 保持无线 ADB 可用（先确保 5555 端口属性存在，再开启 ADB，使 adbd 启动时即监听）
if [ -z "$(getprop persist.adb.tcp.port)" ]; then
    setprop persist.adb.tcp.port 5555
fi
settings put global development_settings_enabled 1
settings put global adb_enabled 1

# 3. 兜底：若系统更新后仍弹锁屏，再关闭一次
sleep 3
wm dismiss-keyguard

# 4. 启动外接触摸唤醒守护（避免重复启动）
if ! pgrep -f "wake_on_touch.sh" >/dev/null 2>&1; then
    nohup sh "$MODDIR/wake_on_touch.sh" >/dev/null 2>&1 &
fi

# 5. 固定横屏（车载中控）：方向守护仅通过 wm 锁定横屏，不改系统自动旋转设置
if ! pgrep -f "display_sync.sh" >/dev/null 2>&1; then
    nohup sh "$MODDIR/display_sync.sh" >/dev/null 2>&1 &
fi

# 6. 看门狗：守护进程若异常退出（被杀/崩溃），最多 60 秒内自动拉起
(
    while true; do
        if ! pgrep -f "wake_on_touch.sh" >/dev/null 2>&1; then
            nohup sh "$MODDIR/wake_on_touch.sh" >/dev/null 2>&1 &
        fi
        if ! pgrep -f "display_sync.sh" >/dev/null 2>&1; then
            nohup sh "$MODDIR/display_sync.sh" >/dev/null 2>&1 &
        fi
        if ! pgrep -f "touch_forward.sh" >/dev/null 2>&1; then
            nohup sh "$MODDIR/touch_forward.sh" >/dev/null 2>&1 &
        fi
        sleep 60
    done
) &

# 7. USB 触摸自愈：重启后扩展坞有 HDMI 输出但触摸设备迟迟不枚举（该机型实测会出现），
#    连续 2 分钟检测不到触摸时重绑定 USB 控制器，等效软件重新插拔（最多 3 次）
(
    HEAL_LOG=/data/local/tmp/usb_heal.log
    fail=0
    tries=0
    while true; do
        sleep 60
        if cmd display get-displays 2>/dev/null | grep -q "Display id [1-9]"; then
            if getevent -pl 2>/dev/null | awk '/name:/ { if (index(tolower($0), "touchscreen") > 0) found=1 } END { exit !found }'; then
                fail=0
                tries=0
            else
                fail=$((fail + 1))
                if [ "$fail" -ge 2 ] && [ "$tries" -lt 3 ]; then
                    echo "$(date '+%m-%d %H:%M:%S') 有外接屏但无触摸，重绑定 USB 控制器 (第 $((tries + 1)) 次)" >> "$HEAL_LOG"
                    echo a600000.ssusb > /sys/bus/platform/drivers/msm-dwc3/unbind 2>/dev/null
                    sleep 3
                    echo a600000.ssusb > /sys/bus/platform/drivers/msm-dwc3/bind 2>/dev/null
                    tries=$((tries + 1))
                    fail=0
                    sleep 30
                fi
            fi
        else
            fail=0
        fi
    done
) &

# 8. PC 模式外接触摸转发守护（仅 PC 模式运行，见 touch_forward.sh）
if ! pgrep -f "touch_forward.sh" >/dev/null 2>&1; then
    nohup sh "$MODDIR/touch_forward.sh" >/dev/null 2>&1 &
fi
