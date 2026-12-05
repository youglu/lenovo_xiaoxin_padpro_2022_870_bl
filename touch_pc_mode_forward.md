# PC 电脑模式外接触摸转发（keep_features v2.1）

> 设备：Lenovo TB138FC（骁龙 870 / SM8250），ZUI 16.0.540（Android 14），Magisk root
> 场景：USB-C 扩展坞接 HDMI 便携屏（ACDC TouchScreen，2560x1600），
>       使用 Motorola Ready For / ZUI「电脑模式」时将平板作为主机
> 结果：电脑模式下外接屏触摸恢复正常；普通镜像模式下不运行，原生触摸不受影响

---

## 1. 问题现象

- **普通模式**（平板镜像/扩展显示到 HDMI）：外接屏触摸正常。
- **电脑模式**（PC mode，外接屏显示 PC 桌面）：触摸外接屏无反应；
  触摸事件实际落到了平板内置屏（display 0）上。
- 外接屏的鼠标（USB HID）正常，只有触摸失效。

---

## 2. 根因

`dumpsys input` 对比两种模式下的 `Touch Input Mapper`：

**普通模式（正常）**

```
Device: ACDC TouchScreen
  Touch Input Mapper (mode - DIRECT):
    Parameters:
      AssociatedDisplay: hasAssociatedDisplay=true, isExternal=true, displayId='6'
    Viewport EXTERNAL: displayId=6, uniqueId=local:4632872209634024964, port=4,
      logicalFrame=[0, 0, 2560, 1600]
```

**电脑模式（异常）**

```
Device: ACDC TouchScreen
  Touch Input Mapper (mode - DIRECT):
    Parameters:
      AssociatedDisplay: hasAssociatedDisplay=true, isExternal=true, displayId=''
    Viewport EXTERNAL: displayId=0, uniqueId=local:4630946931456700289, port=129,
      logicalFrame=[0, 0, 2560, 1600]
```

即：电脑模式下，ZUI 定制的 InputReader 把**外接 HDMI 触摸屏关联到了内置屏 display 0**，
触摸事件全部送往内置屏，外接屏自然收不到。`libinputreader.so` 中包含
`Ready For Touch`、`not Pc mode viewport`、`Pc mode , do not set pen viewport`
等 ZUI 定制字符串，与该行为对应。

补充特征：

- 逻辑 displayId 每次重启都会变化（实测 HDMI 曾为 6、2 等），不能硬编码。
- 电脑模式的 PC 桌面运行在一个虚拟显示（`uniqueId=local:10000, port=16, INTERNAL`）上，
  由窗口管理器镜像到 HDMI 物理显示（HDMI 显示上的输入窗口为 `CLONE`）。
- 键盘磁吸触控板（Lenovo TouchPad）在电脑模式下映射到 PC 桌面显示，属于正常设计。

---

## 3. 已尝试但不可行的方案

### 3.1 IDC 强制关联显示（`touch.displayId`）

思路：给触摸设备写 IDC，指定 `touch.displayId = <HDMI displayId>`，让 InputReader 直接
把触摸映射到 HDMI。

实测：该 ROM 的 InputReader 仅识别 `touch.displayId`（不支持
`touch.associatedDisplayUniqueId` / port），但无论填 0、2 还是 3，mapper 都会变为
**DISABLED**，logcat：

```
InputReader: Ready For Touch
Touch device 'ACDC TouchScreen' could not query the properties of its associated
display. The device will be inoperable until the display size becomes available.
```

（此前一次测试填的是过期的 displayId=6，同样失败。）

结论：该 ROM 下 IDC 显示关联路径不可用。测试用 IDC 已删除并重绑定 USB 接口回滚。

---

## 4. 最终方案：用户态触摸转发

由于无法修正原生映射，改为在用户态接管外接触摸设备：

```
┌──────────────────────────────────────────────────────────────┐
│ touch_forward.sh（Magisk 开机看门狗，仅 PC 模式运行）          │
│   └─ app_process com.touchfwd.Main（转发服务，root）           │
│        │                                                      │
│        ├─ touchgrab /dev/input/event11（Go 静态二进制）        │
│        │     EVIOCGRAB 独占触摸设备（阻断错误原生映射）        │
│        │     原始 input_event 流 → stdout                    │
│        │                                                      │
│        ├─ 解析多点触摸协议 B：SLOT / TRACKING_ID / X / Y       │
│        ├─ 按 SYN_REPORT 批量生成 MotionEvent（DOWN/MOVE/UP）   │
│        ├─ 反射 setDisplayId(HDMI logical displayId)           │
│        ├─ InputManagerGlobal.injectInputEvent(ASYNC)          │
│        └─ 服务启动时 wm size 同步 PC 虚拟显示 = HDMI 分辨率    │
└──────────────────────────────────────────────────────────────┘
```

### 4.1 为什么注入 HDMI 显示可行

电脑模式下，HDMI 显示（如 display 2，2560x1600）本身没有真实窗口，只有从 PC 桌面
虚拟显示克隆过来的 `CLONE` 输入窗口（WorkLauncher 等，frame 覆盖全屏）。向 HDMI 显示
注入触摸后，窗口管理器会通过 clone 窗口把事件转发到 PC 桌面窗口。
`input -d 2 motionevent DOWN/UP` 实测 `TouchStatesByDisplay` 落在 PC 桌面目标上。

### 4.2 为什么需要 touchgrab（EVIOCGRAB）

- 必须**独占**触摸设备，否则原生 InputReader 仍会把同一触摸送到内置屏，产生错乱点击。
- Java 层拿不到带参数的 ioctl：该 ROM 仅有 `Os.ioctlInt(FileDescriptor, int)`（2 参数），
  `libcore.io.Linux` 也没有 3 参数 `ioctl`，无法传 `EVIOCGRAB` 的 arg=1。
- 因此用 Go 交叉编译一个 Android/arm64 静态二进制 `touchgrab`：
  - `open(/dev/input/event11)` + `ioctl(fd, EVIOCGRAB, 1)`；
  - 把读到的 24 字节 `input_event` 原样写入 stdout（管道，无缓冲）；
  - `prctl(PR_SET_PDEATHSIG, SIGKILL)`：Java 服务退出/崩溃时内核自动杀掉 grabber，
    fd 关闭即释放 grab；
  - stdout 管道断开（父进程死亡）时立即退出。

### 4.3 设备节点识别

`/proc/bus/input/devices` 中按名称 `ACDC TouchScreen` 匹配，再用 ABS 能力位区分：

- 触摸接口 `event11`：具备 `ABS_MT_SLOT(47)`、`ABS_MT_POSITION_X(53)`、
  `ABS_MT_POSITION_Y(54)`、`ABS_MT_TRACKING_ID(57)`；
- 鼠标兼容接口 `event12` 同名，但只有 `ABS_X/ABS_Y`，被排除。

### 4.4 坐标系与分辨率统一（重要）

电脑模式的 PC 虚拟显示初始为 **2880x1440（2:1）**，HDMI 为 **2560x1600（16:10）**，
镜像时上下留黑边、画面不满屏，且注入坐标需做 letterbox 换算，导致触摸偏差。

处理：转发服务启动时定位 PC 桌面显示，依次尝试：
`dumpsys window windows` 中 `com.zui.desktoplauncher`/WorkLauncher 窗口的
`mDisplayId`（桌面不在前台也能定位）→ `dumpsys input` 中
`uniqueId=local:10000` 视口的 displayId → `dumpsys window displays` 中
`mCurrentFocus=*WorkLauncher` 所在 display（兼容兜底）。随后执行：

```sh
wm size <HDMI宽>x<HDMI高> -d <PC显示id>
```

使镜像 1:1（实测 clone 窗口 frame 从 `[0,160][2560,1440]` 变为 `[0,0][2560,1600]`），
画面铺满、触摸坐标零换算。HDMI 分辨率在运行时从 `dumpsys input` 的
`Viewport EXTERNAL ... logicalFrame` 动态获取，更换显示器也能自适应。

### 4.5 模式门控与生命周期

- `touch_forward.sh` 每 2 秒检查 `persist.sys.zui.pcmode` 或
  `cmd settings get system zui_pc_mode`，仅 PC 模式拉起转发服务。
- 退出 PC 模式：转发服务自行 `System.exit(0)` → grabber 收到 SIGKILL → fd 关闭 →
  grab 释放 → 原生触摸立即恢复；看门狗转入等待。
- 触摸节点被拔出/重枚举：读取 EOF → 服务退出 → 看门狗 1 秒后重启并重新扫描节点。
- 显示 id 周期校验：每 10 秒复检 HDMI 显示 id/分辨率与 PC 桌面显示 id、
  `wm size` 尺寸；HDMI 线重新握手或虚拟显示重建会分配新 `displayId`，此时主动
  退出并由看门狗重启，避免继续向旧 displayId 注入导致“用几小时后突然失效”。
- 唤醒：PC 模式下 `wake_on_touch.sh` 的 `getevent` 因设备被 grab 收不到事件，
  由转发服务接管——轮询 `dumpsys power`，熄屏时首次触摸注入 `KEYCODE_WAKEUP`
  并 `wm dismiss-keyguard`（该次手势被吞掉）。

---

## 5. 部署与文件

模块 `keep_features v2.1` 新增文件（`keep_features/`）：

| 文件 | 说明 |
|---|---|
| `touch_forward.sh` | PC 模式看门狗：模式检测 + 拉起/守护转发服务 |
| `touchfwd.dex` | 转发服务（app_process）编译产物 |
| `touchgrab` | Go 静态二进制：EVIOCGRAB + 原始事件转发 |
| `src/com/touchfwd/Main.java` | 转发服务源码 |
| `src/grabber/{main.go,go.mod}` | grabber 源码 |

`service.sh` 变更：

- 第 6 节看门狗每 60 秒同时检查 `touch_forward.sh`；
- 新增第 8 节：开机启动 `touch_forward.sh`。

### 构建方法

```bat
:: Java 转发服务（javac 8 + build-tools d8）
javac -encoding UTF-8 -source 1.8 -target 1.8 -classpath android-34\android.jar ^
      -d classes src\com\touchfwd\Main.java
d8 --lib android-34\android.jar --min-api 29 --output out classes\com\touchfwd\*.class
copy out\classes.dex ..\touchfwd.dex

:: touchgrab（Go 交叉编译，无需 NDK）
set GOOS=android&& set GOARCH=arm64&& set CGO_ENABLED=0
go build -trimpath -ldflags "-s -w" -o ..\touchgrab .
```

### 安装 / 更新

```sh
adb push touch_forward.sh touchfwd.dex touchgrab service.sh module.prop /data/local/tmp/
adb shell su -c '
  cp /data/local/tmp/touch_forward.sh /data/local/tmp/touchfwd.dex /data/local/tmp/touchgrab \
     /data/local/tmp/service.sh /data/local/tmp/module.prop /data/adb/modules/keep_features/
  chmod 755 /data/adb/modules/keep_features/{touch_forward.sh,touchgrab,service.sh}
'
# 立即生效（否则等下次开机）：
# 结束 grabber 后转发服务会因事件流中断自动退出，看门狗 1 秒内重新拉起
adb shell su -c 'pkill -f touchgrab'
```

---

## 6. 验证结果

- **普通模式**：转发服务不运行，原生触摸正常（服务退出时 grab 自动释放）。
- **电脑模式**：
  - 外接屏单击、拖动、双指手势正常；
  - `wm size` 统一为 2560x1600 后画面铺满、无黑边，点击位置准确；
  - `dumpsys input` 中 HDMI 显示上的 `WorkLauncher` CLONE 窗口 frame 为
    `[0,0][2560,1600]`。
- **模块化验证**：从 `/data/adb/modules/keep_features/` 启动，日志：

```
[watchdog] watchdog start
[watchdog] pc mode on, start forwarder
[tfwd] inject via InputManagerGlobal
[tfwd] injection ready, setDisplayId=true
[tfwd] HDMI display 2 2560x1600
[tfwd] PC display size ok 2560x1600 (id 3)
[tfwd] forwarding /dev/input/event11 -> display 2, rawMax=32767x32767
[tfwd] grabber /data/adb/modules/keep_features/touchgrab /dev/input/event11
[tfwd] grabber: GRABBED /dev/input/event11
```

---

## 7. 排障

| 现象 | 排查 |
|---|---|
| 电脑模式触摸无效 | `tail /data/local/tmp/touchfwd.log`，确认 watchdog 拉起、`GRABBED` |
| 显示不满/触摸偏移 | 看日志 `PC display size ok/resized`；必要时手动 `wm size <W>x<H> -d <id>` |
| 重启后不生效 | 检查模块 `service.sh` 第 8 节、`touch_forward.sh` 是否可执行 |
| 触摸节点名变化 | 修改 `Main.java` 中 `DEVICE_NAME` 后重新编译 dex |
| 服务残留且触摸被独占 | `pkill -f touchgrab`（Java 服务因事件流中断自动退出，grab 释放） |
| 临时禁用转发 | `pkill -f touch_forward.sh`，再 `pkill -f touchgrab`；或退出电脑模式 |

---

## 8. 已知限制

- 触摸设备按名称 + ABS 能力位识别，更换触摸屏型号需更新 `DEVICE_NAME`。
- 依赖 root（app_process 反射注入 + EVIOCGRAB）。
- `wm size` 会改变 PC 桌面渲染分辨率（DPI 未改，UI 元素比例会略有变化）。
- 熄屏唤醒时首个手势被吞掉（仅用于亮屏）。
- 不转发压感/手写笔数据，仅手指多点触控。
- 仅解决「PC 电脑模式」；普通模式继续使用原生触摸路径。
