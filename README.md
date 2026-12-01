# 联想小新 Pad Pro 2022 骁龙版（TB138FC）Bootloader 解锁实录

> 设备：Lenovo TB138FC（olivine / SM8250 Snapdragon 870 / UFS / A-B 分区）
> 原系统：ZUI 16.0.540（Android 14，`TB138FC_CN_OPEN_USER_Q00028.0_U_ZUI_16.0.540_ST_241116`）
> 结果：**ZUI 16 官方系统 + Bootloader 已解锁**（`fastboot getvar unlocked: yes`）
> 场景：平板无屏幕，所有解锁操作均通过 EDL + fastboot 完成，无需屏幕确认

---

## 1. 结论摘要

| 项目 | 解锁前 | 解锁后 |
|---|---|---|
| `fastboot getvar unlocked` | `no` | **`yes`** |
| `fastboot oem device-info` | `Device unlocked: false` | **`Device unlocked: true`** |
| `ro.boot.flash.locked` | `1` | **`0`** |
| `ro.boot.verifiedbootstate` | `green` | **`orange`** |
| 系统 | ZUI 16.0.540 | ZUI 16.0.540（不变） |
| Bootloader | ZUI16 ABL（无解锁命令） | **ZUI16 ABL（已还原）** |

核心思路：**只临时替换 Bootloader（ABL）**，不降级整个系统。

```
ZUI16 系统（不动）
   ↓ EDL 写入 ZUI14 的 abl.elf 到 abl_a / abl_b
ZUI14 ABL（保留解锁命令）
   ↓ fastboot oem unlock-go（无屏幕可用）或 fastboot flashing unlock（有屏幕）
解锁标志写入安全存储（持久）
   ↓ EDL 写回 ZUI16 官方 abl.elf
ZUI16 官方 ABL + 已解锁
```

---

## 2. 为什么其他方法不行

| 方法 | 结果 |
|---|---|
| `fastboot flashing unlock`（ZUI16 ABL） | `unknown command` |
| `fastboot oem unlock-go`（ZUI16 ABL） | `unknown command` |
| `fastboot flash unlock sn.img`（ZUI16 ABL） | `unknown command` / 无 `unlock` 分区 |
| 跨机型旧 ABL（如 Legion Y700 / TB-J716F 的 ablation） | 可启动，但 `Authenticate failed` —— 解锁 token 与具体机型/硬件绑定 |
| 仅修改 `devinfo` 解锁字节 | ZUI16 ABL 忽略该标志，仍显示 locked |
| 官方 `zui.com/iunlock` 工具 | 仅适用于 ZUI 14/15，ZUI16 不可用 |

参考：GitHub 上同机型同版本的实战记录
`tokitauhid/Root-Lenovo-Xiaoxin-Pad-Pro-2022--TB138FC-`
其方案也是「ABL downgrade bypass」，与本记录一致。

---

## 3. 所需环境与文件

### 工具

| 工具 | 用途 |
|---|---|
| `QSaharaServer.exe` | EDL 阶段加载 firehose programmer |
| `fh_loader.exe` | EDL 分区读写（**必须用 `--sendxml=`**，见第 6 节） |
| `adb.exe` / `fastboot.exe` | 系统通信 / 解锁验证 |
| Qualcomm USB 驱动 | 9008 设备识别 |

以上工具可从官方整包 `TB138_ZUI_16.0.540_Tool\tool\` 与 QPST 安装目录获得。

### 固件

| 文件 | 来源 | 用途 |
|---|---|---|
| `TB138FC_CN_OPEN_USER_Q00028.0_U_ZUI_16.0.540_ST_241116.7z` 或官方 9008 整包 | 联想官方 | 提供 ZUI16 `abl.elf`（还原用）与救砖 |
| `TB138FC_CN_OPEN_USER_Q00024.0_S_ZUI_14.0.625_ST_220901_qpst.zip`（4.23GB） | 免费镜像：<https://mirrors.lolinet.com/firmware/lenowow/2022/Xiaoxin_Pad_Pro_2022_Snapdragon/TB138FC/> | 仅需其中 `image/abl.elf`（151552 字节） |

> 无需下载完整 4.23GB：可用 HTTP Range 从 zip 中央目录定位并只抽取 `image/abl.elf`，脚本见 `scripts/fetch_abl.py`。

---

## 4. 操作步骤

### 4.1 提取 ZUI14 ABL（免整包下载）

```bash
python scripts/fetch_abl.py
# 输出：zui14_abl/abl.elf （151552 字节，ELF32-ARM）
# SHA256: 9706cc4ee7f1db2c13f676c3f5350d091fdffccdaf0f28537f85e4f3cc736a7d
```

原理：读取 zip 末尾 EOCD（含 ZIP64）→ 下载中央目录 → 找到 `image/abl.elf` 的压缩数据偏移 → Range 下载并解压 → CRC 校验。

### 4.2 进入 EDL（9008）

```bash
adb reboot edl
# 若无 adb/系统无法启动：关机后按住音量上，插入 USB
# 设备管理器中应出现：Qualcomm HS-USB QDLoader 9008 (COMx)
```

### 4.3 EDL 写入 ZUI14 ABL（a/b 双槽）

XML（`scripts/write_abl_zui14.xml`）：

```xml
<?xml version="1.0" ?>
<data>
  <program SECTOR_SIZE_IN_BYTES="4096" file_sector_offset="0" filename="abl_zui14.elf" label="abl_a" num_partition_sectors="37" physical_partition_number="4" start_sector="113798" sparse="false"/>
  <program SECTOR_SIZE_IN_BYTES="4096" file_sector_offset="0" filename="abl_zui14.elf" label="abl_b" num_partition_sectors="37" physical_partition_number="4" start_sector="284666" sparse="false"/>
  <power value="reset"/>
</data>
```

命令（COM4 换成实际端口）：

```bat
Qsaharaserver.exe -p \\.\COM4 -s 13:prog_firehose_ddr.elf
fh_loader.exe --port=\\.\COM4 --sendxml=write_abl_zui14.xml ^
  --search_path=. --memoryname=ufs --showpercentagecomplete ^
  --zlpawarehost=1 --noprompt
```

说明：
- `abl_a` 起始扇区 113798、`abl_b` 284666（LUN4，4096 字节/扇区），各 256 扇区（1MB）；ABL 本体 37 扇区（151552 字节）。
- 分区的 GPT 地址可用 `gpt_both4.bin` 或现场 dump 校验。
- 写入完成后设备自动重启。ZUI14 ABL 可以正常引导 ZUI16 系统（实测）。

### 4.4 解锁

**方式 A：无屏幕（本机采用）**

```bash
adb reboot bootloader
fastboot oem unlock-go
```

ZUI14 ABL 保留 `oem unlock-go`，**无需屏幕确认**，执行后设备清数据并重启。
（返回 `OKAY`，随后设备重启进入系统。）

**方式 B：有屏幕**

```bash
adb reboot bootloader
fastboot flashing unlock
```

屏幕出现确认界面：用音量键选择 `Unlock the bootloader`，按电源键确认。

### 4.5 验证解锁

```bash
fastboot getvar unlocked
# unlocked: yes

fastboot oem device-info
# (bootloader) Device unlocked: true
# (bootloader) Device critical unlocked: false

adb shell getprop ro.boot.flash.locked      # 0
adb shell getprop ro.boot.verifiedbootstate # orange
```

### 4.6 写回 ZUI16 官方 ABL

解锁标志保存在安全存储中，恢复 ZUI16 ABL 不会回锁。

```bash
adb reboot edl
# EDL 中：
fh_loader.exe --port=\\.\COM4 --sendxml=restore_abl_zui16.xml ^
  --search_path=. --memoryname=ufs --showpercentagecomplete ^
  --zlpawarehost=1 --noprompt
```

`restore_abl_zui16.xml` 与写入脚本结构相同，仅 `filename` 换为官方 ZUI16 的 `abl.elf`（151552 字节，SHA256 `dec0ac83...`）。

验证已切回 ZUI16 ABL：`fastboot oem unlock-go` 应返回 `FAILED (remote: 'unknown command')`（ZUI14 ABL 才支持该命令），同时 `getvar unlocked` 仍为 `yes`。

---

## 5. 最终状态（实测）

```
fastboot getvar unlocked          → yes
fastboot oem device-info          → Device unlocked: true
adb shell getprop ro.boot.flash.locked      → 0
adb shell getprop ro.boot.verifiedbootstate → orange
adb shell getprop ro.build.display.id       → TB138FC_CN_OPEN_USER_Q00028.0_U_ZUI_16.0.540_ST_241116
adb shell getprop ro.boot.slot_suffix       → _a
```

---

## 6. 关键坑与排查

| 问题 | 原因 | 解决 |
|---|---|---|
| `fh_loader --contentsxml=...` 只执行 `<configure>`，`<program>` 被忽略 | `--contentsxml` 仅解析官方 contents.xml 的 `<download_file>` 标签 | 改用 **`--sendxml=rawprogram.xml`** |
| 含 `<read>` 标签的 XML 整体不执行 | fh_loader 的 XML 解析不支持 `read` 混合模式 | 拆分为纯 `<program>` 写入 XML；读取另行处理 |
| ZUI16 ABL 上所有解锁命令 `unknown command` | Lenovo 在 ZUI16 移除了全部解锁命令 | 临时换 ZUI14 ABL |
| 跨机型 ABL（Y700/J716F）失败 | 解锁 token/证书与机型绑定 | 必须使用 **本机型** 的 ZUI14 ABL |
| 平板无屏幕，无法按键确认 | `flashing unlock` 需要屏幕交互 | 使用 **`oem unlock-go`**（ZUI14 ABL 上免确认） |
| `fastboot reboot edl` 无效 | 客户端不支持该 target；ZUI16 ABL 无 `oem reboot-edl` | `adb reboot edl`，或按键手动进入 9008 |
| 解锁后设备首次开机较慢 | 解锁触发 userdata 清空 | 等待 1-2 分钟 |

---

## 7. 救砖 / 恢复官方系统

使用官方 ZUI16 整包 EDL 刷写（会清空数据）：

```bat
Qsaharaserver.exe -p \\.\COM4 -s 13:image\prog_firehose_ddr.elf
fh_loader.exe --port=\\.\COM4 --search_path=image ^
  --contentsxml=image\contents.xml --setactivepartition=1 ^
  --memoryname=ufs --showpercentagecomplete --zlpawarehost=1 ^
  --noprompt --reset
```

EDL 为硬件级模式，只要 firehose programmer 正确，软件层面不可真正变砖。

---

## 8. 文件校验

| 文件 | 大小 | SHA256 |
|---|---|---|
| ZUI14 `abl.elf` | 151552 | `9706cc4ee7f1db2c13f676c3f5350d091fdffccdaf0f28537f85e4f3cc736a7d` |
| ZUI16 `abl.elf` | 151552 | `dec0ac831b595464fe9032bf236784dbd3a24dad9143287f4adbf7a46ad4c00d` |

---

## 9. 风险提示

- 解锁会**清空全部数据**；
- 可能使 **Widevine L1 降为 L3**（流媒体仅 SD）；
- 失去官方保修；
- **不要在已解锁/已修改分区状态下回锁 Bootloader**，可能导致无法开机；
- 操作有风险，请自行承担。

---

## 10. 仓库内容

```
README.md                    本文档
scripts/fetch_abl.py         从 lolinet 官方包 Range 抽取 ZUI14 abl.elf
scripts/write_abl_zui14.xml  EDL 写入 ZUI14 ABL（a/b 双槽）
scripts/restore_abl_zui16.xml EDL 写回 ZUI16 官方 ABL
```

固件本体因体积与版权原因不随仓库分发，请按第 3 节链接自行下载。
