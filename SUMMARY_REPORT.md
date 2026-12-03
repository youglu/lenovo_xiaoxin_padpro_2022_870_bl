# 小新 Pad Pro 2022（TB138FC）解锁与车载化修复总结报告

> 设备：Lenovo TB138FC（小新 Pad Pro 2022 骁龙版，SM8250 / 8GB）
> 系统：ZUI 16.0.540（Android 14，`TB138FC_CN_OPEN_USER_Q00028.0_U_ZUI_16.0.540_ST_241116`）
> 周期：2026-12-02 ~ 2026-12-03
> 最终状态：Bootloader 已解锁 + Magisk root + ZUI 16 官方系统保留 + 车载功能模块 v2.0 稳定运行

---

## 1. 概述

本报告汇总该平板从 Bootloader 解锁、Root、外接显示/触摸适配到车载场景功能固化的全过程，重点记录各阶段的关键决策、被验证不可行的方案、最终落地方案以及遗留风险。

### 最终状态

| 项目 | 状态 |
|---|---|
| Bootloader | 已解锁（`fastboot getvar unlocked: yes`，`ro.boot.flash.locked=0`，AVB orange） |
| 系统版本 | ZUI 16.0.540（未降级、未刷第三方 ROM） |
| Root | Magisk v27（ZUI 16 官方 boot patch） |
| 分区方案 | A/B 双槽，动态分区 |
| 车载功能模块 | `keep_features v2.0`（Magisk 模块，开机自恢复） |
| 外接显示 | USB-C 扩展坞 → HDMI 便携屏（2560x1600，带触摸），扩展模式使用 |

---

## 2. 阶段一：Bootloader 解锁

### 2.1 已验证不可行的方案

| 方案 | 结论 |
|---|---|
| `fastboot flashing unlock` / `oem unlock-go`（ZUI 16 ABL） | `unknown command`，联想在 ZUI 16 移除了全部解锁命令 |
| 伪装 SN + `fastboot flash unlock sn.img` | 命令与分区均不存在，不可行 |
| 跨机型旧 ABL（Y700 / TB-J716F） | 可启动，但 `flash unlock` 始终 `Authenticate failed`，解锁 token 与机型硬件绑定 |
| 仅修改 `devinfo` 解锁字节 | ZUI 16 ABL 忽略该标志，仍显示 locked |
| 官方 `zui.com/iunlock` 工具 | 仅支持 ZUI 14/15，ZUI 16 不可用 |

### 2.2 最终方案：临时降级 ABL

核心思路：只临时替换 Bootloader（ABL），不降级整个系统。

```
ZUI16 系统（保持不动）
   ↓ EDL(9008) 写入 ZUI14 的 abl.elf 到 abl_a / abl_b
ZUI14 ABL（保留解锁命令）
   ↓ fastboot oem unlock-go（无屏幕确认，适合无屏设备）
解锁标志写入安全存储（持久）
   ↓ EDL 写回 ZUI16 官方 abl.elf
ZUI16 官方 ABL + Bootloader 已解锁
```

关键点：

- 使用**本机型** ZUI14 包的 `abl.elf`（151552 字节，SHA256 `9706cc4e...`），从 4.23GB 官方包中按 ZIP 中央目录 + HTTP Range 仅抽取该文件。
- EDL 写入使用 `QsaharaServer` + `fh_loader --sendxml=`（`--contentsxml` 不支持混合 `<program>` 标签）。
- `abl_a` 起始扇区 113798、`abl_b` 284666（LUN4，4096 字节/扇区）。
- 解锁后 EDL 写回 ZUI16 ABL，解锁标志保留，系统版本不变。

### 2.3 结果

- `fastboot getvar unlocked → yes`
- `fastboot oem device-info → Device unlocked: true`
- `ro.boot.flash.locked → 0`，`ro.boot.verifiedbootstate → orange`
- 系统与数据版本保持 ZUI 16.0.540

---

## 3. 阶段二：Root 与车载功能固化

### 3.1 Root

- 提取 ZUI 16 官方 `boot.img`，Magisk 27 patch 后回刷，保留官方系统。
- 启用 Wi-Fi ADB（`persist.adb.tcp.port=5555`）作为无屏/车载环境的主要调试通道。

### 3.2 keep_features 模块能力

| 功能 | 实现 |
|---|---|
| 禁用锁屏 | `lockscreen.disabled=1` + `locksettings set-disabled true` + `wm dismiss-keyguard` |
| 无线 ADB | 保证 `persist.adb.tcp.port=5555` 并开启 ADB 设置 |
| 固定横屏 | 守护进程检测内置屏/外接屏 rotation，`wm user-rotation lock 0` |
| 外接触摸唤醒 | 熄屏时监听外接屏触摸事件，注入 `KEYCODE_WAKEUP` |
| 进程看门狗 | 每 60 秒检查守护进程，异常退出自动拉起 |
| USB 触摸自愈 | 外接屏在但触摸缺失时自动重绑定 USB 控制器 |

### 3.3 版本演进

| 版本 | 变更 |
|---|---|
| v1.7 | 首版：锁屏禁用、无线 ADB、触摸唤醒、固定横屏 |
| v1.8 | 修复 USB wakeup 使能（改为全量遍历）；getevent 增加 30 秒 timeout 兜底 |
| v1.9 | getevent fd `(deleted)` 每秒检测；service.sh 增加进程看门狗 |
| v2.0 | USB `power/control=on` 常开；USB 触摸自愈（自动重绑定 USB 控制器） |

---

## 4. 阶段三：外接显示与触摸链路

### 4.1 单线 Type-C 方案（失败）

目标：一根 Type-C 线同时承载供电、视频与触摸。

实测结论：不可行，存在互斥死结。

- 显示器不接外接供电 → 扩展坞电源不稳，Hub 反复枚举失败、下游设备无法识别。
- 显示器接外接供电（快充或普通 5V）→ 平板持续误判 USB 口存在液体/碎屑（`moisture_detected=1`），端口被限制。
- 另发现：中间串联弯口 Type-C 转接头会导致触控异常；直连时触摸可短暂正常。

### 4.2 扩展坞方案（最终采用）

```
平板 USB-C → 扩展坞 → HDMI 接便携屏 + USB 接显示器触摸
```

- 触摸设备正常枚举为 `ACDC TouchScreen`，触摸可用。
- 该方案为当前唯一稳定路径。

### 4.3 镜像黑边

- 内置屏 2880x1440（2:1）与外接屏 2560x1600（16:10）物理比例不同。
- 镜像模式等比缩放必然上下黑边，无法在不拉伸变形的前提下消除。
- 车载场景建议使用**扩展模式**（无黑边），或接受镜像黑边。

---

## 5. 阶段四：触摸唤醒失效排障（2026-12-03）

### 5.1 现象

熄屏后双击/触摸外接屏无法点亮平板；守护进程仍在运行但日志不再更新。

### 5.2 根因

1. **getevent 卡死在已删除节点**：扩展坞重枚举后输入节点重新分配，toybox `getevent` 对已删除设备不退出、持续空转（实测 95% CPU），守护进程永久收不到新事件。
2. **USB wakeup 未使能**：原脚本用 `readlink -f` 解析 sysfs 链，在该机型上返回空，触摸屏 USB 端口 `1-1.3.1.4` 的 `power/wakeup` 始终为 `disabled`，系统睡死后触摸中断无法唤醒 CPU。
3. **测试干扰**：系统「充电时保持唤醒」（`stay_on_while_plugged_in=15`）导致熄屏后立即自动点亮。
4. **硬件链路特性**：重启后扩展坞触摸设备约 1~2 分钟才完成枚举，期间可能反复出现/消失。

### 5.3 修复（v2.0）

- 全量遍历 `/sys/bus/usb/devices/*/power/wakeup` 写 `enabled`，`power/control` 写 `on`，每 30 秒重设。
- 每秒检测 getevent 进程 fd 是否 `(deleted)`，发现即杀并重建监听。
- `timeout -s KILL 300` 兜底，防止永久挂死。
- service.sh 看门狗，60 秒内自动拉起异常退出的守护进程。
- USB 触摸自愈：外接屏存在但触摸缺失连续 2 分钟时，自动重绑定 `a600000.ssusb`（最多 3 次）。
- 关闭「充电时保持唤醒」（`stay_on_while_plugged_in=0`）。

### 5.4 验证结果

| 验证项 | 结果 |
|---|---|
| 重启后模块自启 | 通过（日志 `启动 (v2.0)`） |
| 重启后触摸自动枚举 | 通过（约 100 秒） |
| 熄屏后触摸唤醒 | 通过（日志 `触摸唤醒`，屏幕点亮） |
| 看门狗自动恢复 | 通过（实测守护进程退出后自动重启） |
| USB 控制器重绑定恢复 | 通过（触摸长时间不枚举时手动/自动 rebind 生效） |

---

## 6. 关键经验

1. ZUI 16 的 ABL 移除了全部解锁命令，必须使用**本机型**的旧版 ABL 临时降级，跨机型 ABL 因 token 绑定不可用。
2. MTK/骁龙的解锁状态存于安全存储，恢复官方 ABL 不会回锁。
3. 该平板 USB-C 单线直连带触摸便携屏存在不可调和的供电/CC 检测死结，扩展坞是唯一稳定方案。
4. toybox `getevent` 在设备节点删除后的行为不可靠（不退出且空转），必须外部监控 fd 或加超时。
5. 该机型 sysfs 下 `readlink -f` 对 USB 设备链解析失败，涉及 USB 唤醒的操作应直接遍历目录。
6. 车载功能应通过 Magisk 模块实现，避免系统更新或设置重置导致功能丢失。

---

## 7. 遗留风险与建议

| 风险 | 说明 / 建议 |
|---|---|
| 扩展坞 USB-C 物理链路 | 重启后触摸枚举需 1~2 分钟；供电/协商异常时软件只能自动恢复，必要时插拔线缆 |
| 系统 OTA 更新 | 可能移除 root 与模块，建议关闭自动更新；更新后需重新刷 Magisk |
| 镜像模式黑边 | 物理比例不匹配，无法软件消除；建议使用扩展模式 |
| 极端进程被杀 | 守护与看门狗同时失效时，重启平板恢复 |
| 远程调试通道 | 保留 Wi-Fi ADB（5555）便于车载环境远程排查 |

### 日志索引

| 路径 | 内容 |
|---|---|
| `/data/local/tmp/wake_on_touch.log` | 触摸唤醒守护：启动、监听、唤醒、重建 |
| `/data/local/tmp/usb_heal.log` | USB 触摸自愈记录 |

---

## 8. 交付物索引

| 文件 | 说明 |
|---|---|
| `gh_repo/README.md` | TB138FC Bootloader 解锁实录（ZUI14 ABL 降级绕过） |
| `gh_repo/touch_wake_fix.md` | 触摸唤醒失效排障与 keep_features v2.0 方案 |
| `gh_repo/keep_features/` | v2.0 模块源码（module.prop / service.sh / wake_on_touch.sh / display_sync.sh / customize.sh） |
| `work/keep_features_v2.0.zip` | 可安装模块包 |
| `work/write_abl_zui14.xml` / `restore_abl_zui16.xml` | EDL 写入/回写 ABL 脚本 |
| `work/abl_zui14.elf` / `abl_zui16.elf` | 本机型 ABL 固件（已校验） |
