# 外接触摸屏唤醒失效排障与 keep_features v2.0 固化方案

> 设备：Lenovo TB138FC（骁龙 870 / SM8250，A-B 分区）
> 系统：ZUI 16.0.540（Android 14），Magisk v27 root，Bootloader 已解锁
> 场景：平板作为车载中控，经 USB-C 扩展坞接 HDMI 便携屏（带触摸），熄屏后触摸外接屏应唤醒平板
> 结果：问题定位并修复，模块升级至 `keep_features v2.0`，重启后自动生效并已验证

---

## 1. 问题现象

- 触摸唤醒此前一直正常（日志中有多次 `触摸唤醒` 记录）。
- 某次之后，熄屏状态下双击/触摸外接屏不再点亮平板，且平板未重启、系统正常运行。
- 守护进程仍在运行，但日志停留在旧时间点，不再出现新的唤醒记录。

---

## 2. 根因分析

### 2.1 getevent 卡死在已删除的输入节点（直接原因）

扩展坞重新枚举后，触摸屏的输入节点被重新分配（如 event10 → event7 → event10）。
toybox `getevent` 对已删除的 input 设备**不会退出**，而是持续空转（实测占用 95% CPU），
导致守护进程一直持有失效的 fd，永远收不到新节点上的触摸事件。

实测证据：

```
fd 4 -> /dev/input/event10 (deleted)
PID 8767 getevent -l /dev/input/event10   CPU 95%，持续 16 小时
```

### 2.2 触摸屏 USB 端口 wakeup 未使能（次要原因）

原脚本用 `readlink -f` 沿 sysfs 链向上查找 USB 端口并写入 `power/wakeup=enabled`，
但该机型上 `readlink -f` 解析 sysfs 符号链接返回空，使能逻辑实际从未生效。
触摸屏对应设备 `1-1.3.1.4`（`32d7:0010` "TouchScreen"）的 wakeup 一直是 `disabled`，
系统睡死后触摸中断无法唤醒 CPU。

### 2.3 充电时保持唤醒干扰测试

系统开启了「充电时保持唤醒」（`stay_on_while_plugged_in=15`），熄屏键发出后
3 秒即被系统自动点亮，导致无法稳定进入 Dozing 进行测试。已改为 `0`。

### 2.4 重启后触摸枚举延迟/间歇（硬件链路特性）

重启后扩展坞触摸设备约 1~2 分钟才完成枚举，期间可能反复出现/消失；
极端情况下长时间不出现，需重新插拔扩展坞或重绑定 USB 控制器才能恢复。

---

## 3. 解决方案（keep_features v2.0）

模块沿用 Magisk 开机脚本机制，包含四层可靠性保障：

| 层 | 机制 | 作用 |
|---|---|---|
| 1 | 遍历 `/sys/bus/usb/devices/*/power/wakeup` 全量写 `enabled`，`power/control` 写 `on`，每 30 秒重设 | 修复 readlink 失效问题；抵抗 USB 重枚举/autosuspend 导致的唤醒开关丢失 |
| 2 | 每秒检查 `getevent` 进程 fd 是否出现 `(deleted)`，发现即杀，主循环立即重扫节点 | 设备重枚举后 1~2 秒内自动恢复监听（原方案为永久卡死） |
| 3 | `timeout -s KILL 300` 包装 getevent | 兜底，任何未预期情况都不会永久挂死 |
| 4 | service.sh 看门狗每 60 秒检查守护进程存活，异常退出自动拉起 | 进程被杀/崩溃后 60 秒内恢复 |

额外自愈（service.sh 第 7 节）：

- 有条件：检测到外接屏（`Display id >= 1`）但 `getevent` 中无 TouchScreen 设备连续 2 分钟，
  自动重绑定 USB 控制器（`echo a600000.ssusb > .../msm-dwc3/unbind` → `bind`），
  等效软件重新插拔，最多 3 次，成功后计数复位。

### 模块文件

```
keep_features/
├── module.prop        # v2.0 (versionCode 11)
├── customize.sh       # 安装时设置脚本可执行权限
├── service.sh         # 开机恢复设置 + 启动守护 + 看门狗 + USB 触摸自愈
├── wake_on_touch.sh   # 触摸唤醒守护（wakeup 使能 + fd 失效检测 + timeout 兜底）
└── display_sync.sh    # 固定横屏（内置屏 + 外接屏）
```

---

## 4. 验证结果（真机实测）

| 验证项 | 结果 |
|---|---|
| 模块安装后重启 | 通过：开机日志 `启动 (v2.0)`，守护进程由 service.sh 自动拉起 |
| 重启后触摸枚举 | 通过：约 100 秒后 ACDC TouchScreen 自动出现 |
| 熄屏后触摸唤醒 | 通过：日志出现 `触摸唤醒 (/dev/input/event10)`，屏幕点亮 |
| 看门狗 | 通过：实测守护进程退出后自动重启（14:59:34 新实例启动） |
| USB 控制器重绑定恢复 | 通过：触摸长时间不枚举时执行 rebind，设备重新枚举并稳定 |
| 充电保持唤醒关闭 | 通过：`stay_on_while_plugged_in=0`，熄屏不再自动点亮 |

---

## 5. 部署与运维

### 部署

```bash
adb push keep_features_v2.0.zip /data/local/tmp/
adb shell su -c "magisk --install-module /data/local/tmp/keep_features_v2.0.zip"
# 重启生效
adb reboot
```

### 日志

| 路径 | 内容 |
|---|---|
| `/data/local/tmp/wake_on_touch.log` | 守护进程：启动、监听节点、触摸唤醒、重建周期 |
| `/data/local/tmp/usb_heal.log` | USB 触摸自愈：重绑定 USB 控制器记录 |

### 排查指引

- 熄屏后触摸不亮时，先看 `wake_on_touch.log`：
  - 有 `触摸唤醒` 但屏幕未亮 → 检查 `input keyevent 224` 是否被系统拦截；
  - 无 `触摸唤醒` 且长时间无新 `监听` → 检查触摸设备是否在 `getevent -pl` 中（USB 链路问题）；
  - 反复出现 `监听结束，重建` → USB 链路不稳定（供电/线缆），必要时插拔扩展坞。
- 有外接屏但无触摸设备：等待自愈（最长约 2 分钟）或手动执行
  `/sys/bus/platform/drivers/msm-dwc3/unbind` → `bind` 重绑定 USB 控制器。

---

## 6. 残留风险

- **扩展坞 USB-C 物理链路**：重启后触摸枚举约需 1~2 分钟属正常；若供电/CC 协商异常导致持续掉线，
  软件只能自动恢复，必要时仍需插拔一次线缆。该问题属硬件/固件层，无法通过软件根治。
- **系统 OTA 更新**：可能移除 root 与模块，建议关闭系统自动更新；更新后需重新刷入 Magisk。
- **极端情况**：守护进程与看门狗同时被杀，重启平板即可恢复。

---

## 7. 变更记录

| 版本 | 变更 |
|---|---|
| v1.7 | 禁用锁屏、无线 ADB、触摸唤醒（单层，readlink 使能）、固定横屏 |
| v1.8 | 修复 USB wakeup 使能（全量遍历）；getevent 加 30 秒 timeout 兜底 |
| v1.9 | fd `(deleted)` 1 秒快速检测；service.sh 增加进程看门狗 |
| v2.0 | USB `power/control=on` 常开；USB 触摸自愈（外接屏在但触摸缺失时自动重绑定控制器） |
