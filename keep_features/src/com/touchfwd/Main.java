package com.touchfwd;

import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * PC 电脑模式外接触摸转发服务（keep_features v2.1）。
 *
 * <h3>要解决的问题</h3>
 * ZUI 在「电脑模式 / Ready For PC mode」下，定制的 InputReader 会把外接 HDMI 触摸屏
 * （ACDC TouchScreen，USB 接口）错误关联到内置屏 display 0，导致：
 * <ul>
 *   <li>触摸外接屏时，事件全部送到平板内置屏，外接屏毫无反应；</li>
 *   <li>错误的原生映射还会在内置屏上产生误点击，无法简单“再注入一份”了事。</li>
 * </ul>
 * 该 ROM 只支持 IDC 的 {@code touch.displayId}，但实测任何 displayId 都会让 Touch
 * Input Mapper 变为 DISABLED（logcat: "could not query the properties of its
 * associated display"），因此原生配置路径不可用。
 *
 * <h3>本服务的做法</h3>
 * <ol>
 *   <li>启动 Go 小工具 {@code touchgrab}：打开 /dev/input/eventN 并执行 EVIOCGRAB
 *       独占该设备，阻断系统 InputReader 的错误映射，同时把原始 24 字节
 *       {@code struct input_event} 原样写到 stdout；</li>
 *   <li>本进程从子进程 stdout 读取事件流，按 Linux 多点触控协议 B
 *       （ABS_MT_SLOT / ABS_MT_TRACKING_ID / ABS_MT_POSITION_X / Y）重建触摸状态；</li>
 *   <li>在每个 SYN_REPORT 处把状态变化翻译成 MotionEvent（DOWN/MOVE/UP/POINTER_*），
 *       通过反射 {@code MotionEvent.setDisplayId()} 指定 HDMI 逻辑显示，再调用
 *       {@code InputManager.injectInputEvent(ASYNC)} 注入；</li>
 *   <li>电脑模式下 PC 桌面运行在虚拟显示上并被镜像到 HDMI（HDMI 上的输入窗口是
 *       CLONE），因此注入到 HDMI 显示后，窗口管理器会把触摸转发到 PC 桌面窗口；</li>
 *   <li>启动时把 PC 虚拟显示分辨率调整为 HDMI 的分辨率（wm size），让镜像 1:1，
 *       画面铺满且触摸坐标无需再换算 letterbox 偏移；</li>
 *   <li>仅在 PC 模式运行：模式关闭立即退出，进程退出时 fd 关闭，内核自动释放 grab，
 *       原生触摸随即恢复（普通模式下完全不影响系统原有行为）。</li>
 * </ol>
 *
 * <h3>进程生命周期</h3>
 * 由 Magisk 模块的 {@code touch_forward.sh} 看门狗拉起：检测到 PC 模式时以前台子进程
 * 方式运行本服务，服务退出后 1 秒重启；非 PC 模式时看门狗只做轮询。
 * 因此本服务不需要、也不应该处理模式切换后的存活问题，直接 {@code System.exit}
 * 结束进程是最可靠的 grab 释放手段。
 */
public final class Main {
    /** 日志文件路径。看门狗、本服务、grabber 的 stderr 都汇总到这里。 */
    private static final String LOG = "/data/local/tmp/touchfwd.log";

    /**
     * 外接触摸设备的名称（/proc/bus/input/devices 中的 N: Name）。
     * 更换便携屏/触摸屏型号时需要同步修改。
     */
    private static final String DEVICE_NAME = "ACDC TouchScreen";

    // ---------------- Linux input 子系统常量 ----------------
    // 数值来自 <linux/input-event-codes.h>，用十六进制书写与内核头文件保持一致。

    /** 事件类型：同步事件。 */
    private static final int EV_SYN = 0;
    /** SYN_REPORT：表示一帧完整事件结束，可提交给上层。 */
    private static final int SYN_REPORT = 0;
    /** SYN_DROPPED：内核缓冲区溢出丢事件，当前触摸状态已不可信，需要取消手势。 */
    private static final int SYN_DROPPED = 3;
    /** 事件类型：按键事件（本服务只关心 BTN_TOUCH，实际以 tracking id 为准）。 */
    private static final int EV_KEY = 1;
    /** BTN_TOUCH：手指/笔是否接触面板（0x14a = 330）。 */
    private static final int BTN_TOUCH = 0x14a;
    /** 事件类型：绝对坐标事件。 */
    private static final int EV_ABS = 3;
    /** ABS_MT_SLOT：切换当前操作的触点槽位（协议 B）。 */
    private static final int ABS_MT_SLOT = 0x2f;
    /** ABS_MT_POSITION_X：触点 X 原始坐标。 */
    private static final int ABS_MT_POSITION_X = 0x35;
    /** ABS_MT_POSITION_Y：触点 Y 原始坐标。 */
    private static final int ABS_MT_POSITION_Y = 0x36;
    /** ABS_MT_TRACKING_ID：触点身份标识；-1 表示该槽位触点抬起。 */
    private static final int ABS_MT_TRACKING_ID = 0x39;

    // ---------------- 运行期共享状态（主线程/读线程/唤醒线程共享） ----------------

    /**
     * 目标 HDMI 逻辑显示 id。每次开机/重新插拔后 displayId 都会变化，
     * 所以必须从 dumpsys 动态解析，不能硬编码。-1 表示尚未解析。
     */
    private static volatile int sDisplayId = -1;

    /** HDMI 逻辑显示宽度（像素），用于把原始坐标缩放到显示坐标。 */
    private static volatile int sPanelW = 0;

    /** HDMI 逻辑显示高度（像素）。 */
    private static volatile int sPanelH = 0;

    /**
     * 触摸面板原始坐标最大值（X/Y 轴）。由 getevent -lp 查询得到，
     * 该设备实测为 32767；游标超范围时映射会做截断。
     */
    private static volatile int sMaxX = 32767;
    private static volatile int sMaxY = 32767;

    /**
     * 屏幕是否处于唤醒（交互）状态。由 wakePoller 定期刷新。
     * 熄屏时第一次触摸会被吞掉并注入 KEYCODE_WAKEUP，用于点亮屏幕。
     */
    private static volatile boolean sAwake = true;

    /** InputManager（或 InputManagerGlobal / IInputManager）实例，通过反射获得。 */
    private static Object sInputManager;

    /** {@code injectInputEvent(InputEvent, int)} 方法句柄。 */
    private static Method sInject;

    /** {@code MotionEvent.setDisplayId(int)} 方法句柄（@hide API）。 */
    private static Method sSetDisplayId;

    /** 上次通过 cmd settings 查询 zui_pc_mode 的时间（毫秒，uptimeMillis）。 */
    private static long sLastSettingsCheck = 0;

    /** 缓存的 Settings.System zui_pc_mode 值，避免频繁启动子进程。 */
    private static boolean sSettingPc = false;

    /** 是否已把 PC 桌面虚拟显示调整为 HDMI 分辨率（每个进程生命周期只做一次）。 */
    private static boolean sSizeEnsured = false;

    /**
     * 已确认的 PC 桌面（WorkLauncher）显示 id。
     * 与 sDisplayId 一样，PC 桌面显示可能在退出/重进电脑模式、或系统重建虚拟
     * 显示后换成新的 id；周期性校验发现变化时退出进程重启，避免向旧 id 注入。
     */
    private static volatile int sPcDisplayId = -1;

    /** 上次周期性校验显示状态（HDMI id / PC id / 尺寸）的时间，ms（uptimeMillis）。 */
    private static long sLastDisplayCheck = 0;

    /**
     * 入口。
     *
     * @param args 可选参数：{@code selftest} 打印诊断信息（设备节点、注入能力、
     *             HDMI display、PC 模式、helper 路径）后退出；无参数则进入服务循环。
     */
    public static void main(String[] args) {
        try {
            // app_process 以应用类加载器运行，访问 @hide API 会触发 hidden API 限制，
            // 先把所有隐藏 API 加入豁免名单（仅 root 场景使用）。
            hiddenApiExemptions();
            if (args.length > 0 && "selftest".equals(args[0])) {
                selftest();
                return;
            }
            runService();
        } catch (Throwable t) {
            log("FATAL " + t);
            System.exit(9);
        }
    }

    // ============================ 服务主循环 ============================

    /**
     * 服务主流程：
     * <pre>
     * 初始化注入能力 -> 启动唤醒轮询线程
     *   loop:
     *     PC 模式关闭 ?    -> exit(0)（看门狗停止重启，grab 由内核释放）
     *     未解析 HDMI ?    -> 解析 displayId + 分辨率（失败则 2s 重试）
     *     未同步显示尺寸 ? -> wm size 把 PC 桌面显示改成 HDMI 分辨率
     *     读线程已死亡 ?   -> exit(3)（交给看门狗重启，重新扫描节点）
     *     读线程未启动 ?   -> 扫描触摸节点、读取坐标范围、启动 TouchReader
     *     每 1.5s 循环一次
     * </pre>
     * 注意：读线程用阻塞方式读取 grabber 的 stdout，只有结束整个进程才能可靠地
     * 停止它并释放 grab，因此这里所有异常路径都选择 System.exit。
     */
    private static void runService() {
        log("service start (pid=" + android.os.Process.myPid() + ")");
        try {
            initInjection();
        } catch (Throwable t) {
            // InvocationTargetException 的真实原因在 cause 中，展开打印便于排障。
            Throwable c = t instanceof java.lang.reflect.InvocationTargetException
                    ? ((java.lang.reflect.InvocationTargetException) t).getTargetException() : t;
            log("init injection failed: " + c);
            System.exit(2);
        }

        // 唤醒状态轮询线程：每 4 秒执行一次 dumpsys power，更新 sAwake。
        // 独立线程避免阻塞触摸读取；4 秒的延迟只影响“熄屏后立刻触摸”的极端情况。
        Thread wp = new Thread(new Runnable() {
            @Override
            public void run() {
                wakePoller();
            }
        }, "wake-poller");
        wp.setDaemon(true);
        wp.start();

        TouchReader reader = null;
        while (true) {
            // 1) 模式门控：一旦退出 PC 模式就结束进程，释放 grab 恢复原生触摸。
            if (!inPcMode()) {
                log("PC mode off, exit");
                System.exit(0);
            }

            // 2) 解析 HDMI 逻辑显示：displayId 每次开机都会变，必须动态查询。
            if (sDisplayId < 0) {
                int[] d = resolveHdmiDisplay();
                if (d == null) {
                    sleep(2000);
                    continue;
                }
                sDisplayId = d[0];
                sPanelW = d[1];
                sPanelH = d[2];
                log("HDMI display " + d[0] + " " + d[1] + "x" + d[2]);
            }

            // 3) 把 PC 桌面虚拟显示调整为 HDMI 分辨率，使镜像 1:1：
            //    否则 2880x1440 -> 2560x1600 会产生上下黑边，且触摸存在 letterbox 偏移。
            if (!sSizeEnsured) {
                if (!ensurePcDisplaySize(sPanelW, sPanelH)) {
                    // PC 桌面窗口还没出现，稍后重试。
                    sleep(1500);
                    continue;
                }
                sSizeEnsured = true;
            }

            // 3.5) 周期性校验显示状态（10 秒一次）。
            //      HDMI 线重新握手、显示器休眠唤醒、PC 桌面重建都可能分配新的
            //      displayId。若继续向旧 id 注入，事件会落到已经不存在的显示上，
            //      表现为“转发用了几个小时突然失效”。检测到变化就退出进程，
            //      由看门狗用新的 displayId 重启（grab 会随之重新建立）。
            long tnow = SystemClock.uptimeMillis();
            if (tnow - sLastDisplayCheck > 10000) {
                sLastDisplayCheck = tnow;

                // (a) HDMI 目标显示是否变化（id 或分辨率）。
                int[] nd = resolveHdmiDisplay();
                if (nd != null && (nd[0] != sDisplayId || nd[1] != sPanelW || nd[2] != sPanelH)) {
                    log("HDMI display changed " + sDisplayId + "->" + nd[0] + " "
                            + nd[1] + "x" + nd[2] + ", exit for restart");
                    System.exit(4);
                }

                // (b) PC 桌面显示是否变化（重建后会得到新 id）。
                int pc = findPcDisplayId();
                if (pc >= 0 && pc != sPcDisplayId) {
                    log("PC display changed " + sPcDisplayId + "->" + pc + ", exit for restart");
                    System.exit(4);
                }

                // (c) 尺寸是否被系统重置/改动；是则下一轮重新执行 wm size。
                if (pc >= 0 && pc == sPcDisplayId) {
                    int[] sz = displaySize(pc);
                    if (sz != null && (sz[0] != sPanelW || sz[1] != sPanelH)) {
                        log("PC display size drifted " + sz[0] + "x" + sz[1]
                                + ", re-apply " + sPanelW + "x" + sPanelH);
                        sSizeEnsured = false;
                    }
                }
            }

            // 4) 读线程死亡（触摸节点被拔出/重枚举、grabber 异常退出等）：
            //    结束进程交给看门狗重启，新一轮会重新扫描节点。
            if (reader != null && !reader.isAlive()) {
                log("reader died, exit for restart");
                System.exit(3);
            }

            // 5) 首次启动读线程：扫描节点、读取原始坐标范围、开始转发。
            if (reader == null) {
                String node = findTouchNode();
                if (node == null) {
                    log("touch node not found");
                    sleep(2000);
                    continue;
                }
                // 原始坐标最大值从 evdev 能力查询，避免硬编码（本机为 32767）。
                int[] rng = readAbsRange(node);
                if (rng != null) {
                    sMaxX = rng[0];
                    sMaxY = rng[1];
                }
                reader = new TouchReader(node);
                reader.start();
                log("forwarding " + node + " -> display " + sDisplayId
                        + ", rawMax=" + sMaxX + "x" + sMaxY);
            }
            sleep(1500);
        }
    }

    /**
     * 判断当前是否处于 ZUI 电脑模式。
     * <p>
     * 使用两个来源做“或”判断，防止某个来源在切换瞬间不同步：
     * <ul>
     *   <li>{@code persist.sys.zui.pcmode} 属性：ZUI 进入 PC 模式时置 1，退出置 0；</li>
     *   <li>{@code Settings.System zui_pc_mode}：设置界面中的实际开关。</li>
     * </ul>
     * settings 查询需要启动 {@code cmd} 子进程，代价较高，因此缓存 5 秒。
     */
    private static boolean inPcMode() {
        long now = SystemClock.uptimeMillis();
        if (now - sLastSettingsCheck > 5000) {
            sSettingPc = "1".equals(exec("cmd settings get system zui_pc_mode").trim());
            sLastSettingsCheck = now;
        }
        String prop = exec("getprop persist.sys.zui.pcmode").trim();
        return "1".equals(prop) || sSettingPc;
    }

    // ============================ 触摸读取与状态机 ============================

    /**
     * 一个已下发的触点（指针）。
     * <p>
     * {@code id} 直接使用触点槽位号（0..15），原因：
     * <ul>
     *   <li>MotionEvent 的 pointer id 必须稳定且通常要求小于 32；</li>
     *   <li>协议 B 中同一个手指在一次手势内保持同一 slot，slot 号天然稳定且唯一；</li>
     *   <li>槽位在手指抬起后可被复用，此时旧指针已从 sent 列表移除，不会冲突。</li>
     * </ul>
     * 坐标为已缩放后的 HDMI 显示坐标。
     */
    private static final class Ptr {
        /** 指针 id（= evdev slot 编号）。 */
        final int id;
        /** 显示坐标 X（像素）。 */
        float x;
        /** 显示坐标 Y（像素）。 */
        float y;

        Ptr(int id, float x, float y) {
            this.id = id;
            this.x = x;
            this.y = y;
        }
    }

    /**
     * 触摸读取线程：启动 touchgrab 子进程，持续解析其 stdout 上的原始事件流，
     * 维护协议 B 状态并按帧注入 MotionEvent。
     */
    private static final class TouchReader extends Thread {
        /** 触摸设备节点路径，如 /dev/input/event11。 */
        private final String path;

        /**
         * 协议 B 的槽位状态表（最多 16 个 slot，本设备实际支持 0..9）。
         * slotId[i] >= 0 表示该槽位有活动触点，值为内核分配的 tracking id；
         * -1 表示空闲。
         */
        private final int[] slotId = new int[16];
        /** 各槽位最新的原始 X 坐标。 */
        private final int[] slotX = new int[16];
        /** 各槽位最新的原始 Y 坐标。 */
        private final int[] slotY = new int[16];

        /**
         * 已经注入到系统的触点集合（按注入顺序）。
         * 用它与当前活动触点集合做差，推导出 DOWN/UP/MOVE 等动作。
         */
        private final List<Ptr> sent = new ArrayList<Ptr>();

        /** 当前协议 B 操作槽位（ABS_MT_SLOT 事件切换）。 */
        private int curSlot = 0;

        /** 当前 SYN 帧内是否有状态变化，避免空帧重复注入。 */
        private boolean changed = false;

        /**
         * 是否正在“吞掉”一次手势。用于熄屏唤醒：点亮屏幕的那次触摸不注入，
         * 直到所有手指抬起后才恢复转发，避免唤醒动作误点桌面。
         */
        private boolean suppressGesture = false;

        /** 当前手势的按下时间戳（MotionEvent downTime），抬手后清零。 */
        private long downTime = 0;

        TouchReader(String path) {
            super("touch-reader");
            this.path = path;
            setDaemon(true);
            Arrays.fill(slotId, -1);
        }

        /**
         * 线程主体：
         * <ol>
         *   <li>定位 touchgrab（模块目录，dev 环境回退到 /data/local/tmp）；</li>
         *   <li>启动子进程并把其 stderr 转发到日志（GRABBED / EVIOCGRAB 错误等）；</li>
         *   <li>以 24 字节为单位循环读取 stdout（64 位 ARM 上 struct input_event
         *       为 16 字节 timeval + 2+2+4 字节 type/code/value）；</li>
         *   <li>任何异常（EOF 表示 grabber 退出）都先取消当前手势，再 exit(5)
         *       让看门狗重启整个服务。</li>
         * </ol>
         */
        @Override
        public void run() {
            Process grabber = null;
            try {
                // grabber 路径：看门狗通过 TOUCHFWD_HELPER 注入；缺省用模块内路径。
                String helper = System.getenv("TOUCHFWD_HELPER");
                if (helper == null || helper.length() == 0) {
                    helper = "/data/adb/modules/keep_features/touchgrab";
                }
                if (!new java.io.File(helper).exists()) {
                    helper = "/data/local/tmp/touchgrab";
                }
                grabber = new ProcessBuilder(helper, path).start();

                // stderr 泵：把 grabber 的诊断输出（GRABBED / 错误原因）汇入日志。
                // 必须在独立线程读取，否则 stderr 缓冲区写满会阻塞 grabber。
                final Process gp = grabber;
                Thread err = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            BufferedReader r = new BufferedReader(
                                    new InputStreamReader(gp.getErrorStream()));
                            String line;
                            while ((line = r.readLine()) != null) {
                                log("grabber: " + line);
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                }, "grabber-stderr");
                err.setDaemon(true);
                err.start();

                log("grabber " + helper + " " + path);
                DataInputStream in = new DataInputStream(
                        new BufferedInputStream(grabber.getInputStream(), 65536));
                byte[] rec = new byte[24];
                while (true) {
                    // readFully 保证每次读到完整的一条 input_event（管道可能分片）。
                    in.readFully(rec);
                    handle(rec);
                }
            } catch (Throwable t) {
                // grabber 退出（设备拔出、被 pkill、grab 失败等）都会让 readFully 抛异常。
                log("reader ended: " + t);
                if (!sent.isEmpty()) {
                    // 手势进行中丢设备时给系统发 CANCEL，避免窗口保持“按下”状态。
                    send(MotionEvent.ACTION_CANCEL, sent, SystemClock.uptimeMillis(), downTime);
                    sent.clear();
                }
                Main.sleep(500);
                System.exit(5);
            } finally {
                if (grabber != null) {
                    // 兜底：确保子进程结束（正常情况下退出进程时 PDEATHSIG 已处理）。
                    grabber.destroy();
                }
            }
        }

        /**
         * 解析一条 24 字节 input_event 并更新协议 B 状态。
         * <p>
         * 结构（64 位）：
         * <pre>
         * offset 0  : struct timeval { long sec; long usec; }  (16 字节)
         * offset 16 : __u16 type
         * offset 18 : __u16 code
         * offset 20 : __s32 value
         * </pre>
         * 本服务只关心 EV_ABS（多指状态）与 EV_SYN（帧边界/丢包）。
         */
        private void handle(byte[] r) {
            int type = u16(r, 16);
            int code = u16(r, 18);
            int value = s32(r, 20);
            if (type == EV_ABS) {
                switch (code) {
                    case ABS_MT_SLOT:
                        // 后续 ABS_MT_* 事件作用于该槽位。
                        if (value >= 0 && value < 16) {
                            curSlot = value;
                        }
                        break;
                    case ABS_MT_TRACKING_ID:
                        // >=0：该槽位按下（内核分配的新 tracking id）；
                        // -1 ：该槽位抬起。
                        slotId[curSlot] = value < 0 ? -1 : value;
                        changed = true;
                        break;
                    case ABS_MT_POSITION_X:
                        slotX[curSlot] = value;
                        changed = true;
                        break;
                    case ABS_MT_POSITION_Y:
                        slotY[curSlot] = value;
                        changed = true;
                        break;
                    default:
                        // 压力/接触面积等轴本设备未上报，忽略。
                        break;
                }
            } else if (type == EV_KEY && code == BTN_TOUCH) {
                // 本设备会同时上报 BTN_TOUCH，但按下/抬起的可靠判定以 tracking id 为准，
                // 因此这里不做处理（保留分支用于说明）。
            } else if (type == EV_SYN) {
                if (code == SYN_REPORT) {
                    // 一帧结束：只有状态变化过才注入，减少冗余 MOVE。
                    if (changed) {
                        changed = false;
                        flush();
                    }
                } else if (code == SYN_DROPPED) {
                    // 内核事件缓冲区溢出，当前槽位状态不可信：
                    // 清空本地状态，并对系统发出 CANCEL 结束已注入的手势。
                    Arrays.fill(slotId, -1);
                    changed = false;
                    if (!sent.isEmpty()) {
                        send(MotionEvent.ACTION_CANCEL, sent, SystemClock.uptimeMillis(), downTime);
                        sent.clear();
                        downTime = 0;
                    }
                }
            }
        }

        /**
         * 把当前槽位状态与已注入状态做差，生成并注入一帧 MotionEvent。
         * <p>
         * 处理顺序（与 Android 输入语义一致）：
         * <ol>
         *   <li>熄屏唤醒判断：若当前无活动手势、系统在睡眠，则本次手势整体吞掉，
         *       只注入唤醒键；</li>
         *   <li>先处理抬起的触点：多余触点用 ACTION_POINTER_UP（actionIndex 为
         *       sent 中的下标），最后一个触点用 ACTION_UP；</li>
         *   <li>再处理新增的触点：第一个用 ACTION_DOWN，之后用 ACTION_POINTER_DOWN；</li>
         *   <li>最后处理位移：任一触点移动超过 0.5 像素则注入 ACTION_MOVE。</li>
         * </ol>
         * 同一帧内多次按下/抬起会按上述顺序拆成多个 MotionEvent 依次注入。
         */
        private void flush() {
            long now = SystemClock.uptimeMillis();

            // 收集当前活动的触点（slot 升序），并完成原始坐标 -> 显示坐标换算。
            List<Ptr> cur = new ArrayList<Ptr>();
            for (int i = 0; i < 16; i++) {
                if (slotId[i] >= 0) {
                    cur.add(new Ptr(i, mapX(slotX[i]), mapY(slotY[i])));
                }
            }

            // 唤醒抑制阶段：只跟踪状态，不注入；所有手指抬起后解除抑制。
            if (suppressGesture) {
                sent.clear();
                sent.addAll(cur);
                if (cur.isEmpty()) {
                    suppressGesture = false;
                }
                return;
            }

            // 熄屏状态下的首次触摸：点亮屏幕并吞掉整个手势，避免误点桌面。
            if (sent.isEmpty() && !cur.isEmpty() && !sAwake) {
                log("touch while asleep -> wake");
                suppressGesture = true;
                sent.addAll(cur);
                wakeDevice();
                return;
            }

            // 1) 先刷新仍在屏幕上的触点坐标，保证后续事件携带最新位置。
            for (Ptr p : sent) {
                Ptr c = find(cur, p.id);
                if (c != null) {
                    p.x = c.x;
                    p.y = c.y;
                }
            }

            // 2) 处理抬起的触点：
            //    还有多个触点时发 ACTION_POINTER_UP，最后一个触点发 ACTION_UP。
            //    POINTER_UP 事件本身仍需包含正在抬起的那个指针（用最后的坐标）。
            while (true) {
                int idx = -1;
                for (int i = 0; i < sent.size(); i++) {
                    if (find(cur, sent.get(i).id) == null) {
                        idx = i;
                        break;
                    }
                }
                if (idx < 0) {
                    break;
                }
                if (sent.size() == 1) {
                    send(MotionEvent.ACTION_UP, sent, now, downTime);
                    sent.clear();
                    downTime = 0;
                } else {
                    send(MotionEvent.ACTION_POINTER_UP
                            | (idx << MotionEvent.ACTION_POINTER_INDEX_SHIFT), sent, now, downTime);
                    sent.remove(idx);
                }
            }

            // 3) 处理新增触点：第一个指针发 ACTION_DOWN 并记录 downTime，
            //    后续指针发 ACTION_POINTER_DOWN（actionIndex 为新指针在本次数组中的下标）。
            while (true) {
                int idx = -1;
                for (int i = 0; i < cur.size(); i++) {
                    if (find(sent, cur.get(i).id) == null) {
                        idx = i;
                        break;
                    }
                }
                if (idx < 0) {
                    break;
                }
                Ptr p = cur.get(idx);
                sent.add(p);
                if (sent.size() == 1) {
                    downTime = now;
                    send(MotionEvent.ACTION_DOWN, sent, now, downTime);
                } else {
                    send(MotionEvent.ACTION_POINTER_DOWN
                            | ((sent.size() - 1) << MotionEvent.ACTION_POINTER_INDEX_SHIFT), sent, now, downTime);
                }
            }

            // 4) 处理移动：阈值 0.5 像素，过滤传感器抖动产生的无效 MOVE。
            if (!sent.isEmpty()) {
                boolean moved = false;
                for (Ptr p : sent) {
                    Ptr c = find(cur, p.id);
                    if (c != null && (Math.abs(c.x - p.x) >= 0.5f || Math.abs(c.y - p.y) >= 0.5f)) {
                        p.x = c.x;
                        p.y = c.y;
                        moved = true;
                    }
                }
                if (moved) {
                    send(MotionEvent.ACTION_MOVE, sent, now, downTime);
                }
            }
        }

        /** 按指针 id 在列表中查找触点；找不到返回 null。 */
        private Ptr find(List<Ptr> list, int id) {
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).id == id) {
                    return list.get(i);
                }
            }
            return null;
        }
    }

    /**
     * 原始坐标 -> 显示坐标的线性映射。
     * <p>
     * 触摸面板上报 0..sMaxX/0..sMaxY（本机 32767），对应整个 HDMI 逻辑显示
     * 0..sPanelW-1 / 0..sPanelH-1。仅做比例缩放，不做翻转/旋转：
     * 该面板在普通模式下由系统原生映射即可正确控制 HDMI，方向与原点一致。
     * 越界值截断到显示边缘，避免注入非法坐标。
     */
    private static float mapX(int raw) {
        float v = raw * (float) sPanelW / (float) sMaxX;
        if (v < 0) {
            return 0;
        }
        if (v > sPanelW - 1) {
            return sPanelW - 1;
        }
        return v;
    }

    /** 同 {@link #mapX(int)}，Y 轴映射。 */
    private static float mapY(int raw) {
        float v = raw * (float) sPanelH / (float) sMaxY;
        if (v < 0) {
            return 0;
        }
        if (v > sPanelH - 1) {
            return sPanelH - 1;
        }
        return v;
    }

    // ============================ 事件注入 ============================

    /** 取异常链最底层的 cause，便于日志显示真实原因。 */
    private static Throwable root(Throwable t) {
        while (t.getCause() != null) {
            t = t.getCause();
        }
        return t;
    }

    /**
     * 初始化事件注入能力（全部通过反射访问 @hide API）。
     * <p>
     * Android 14 上 {@code InputManager.getInstance()} 在该 ROM 会抛
     * NullPointerException，因此按以下顺序尝试三种路径：
     * <ol>
     *   <li>{@code android.hardware.input.InputManager}（传统入口）；</li>
     *   <li>{@code android.hardware.input.InputManagerGlobal}（Android 14 实际实现）；</li>
     *   <li>直接拿 {@code ServiceManager.getService("input")} 的
     *       {@code IInputManager} binder 代理，调用 AIDL 的 injectInputEvent。</li>
     * </ol>
     * 同时解析 {@code MotionEvent.setDisplayId(int)} —— 用它把注入事件定向到
     * 指定的逻辑显示（这是 `input -d <displayId>` 的内部实现方式）。
     */
    private static void initInjection() throws Exception {
        Throwable first = null;

        // 路径 1：InputManager.getInstance().injectInputEvent()
        try {
            Class<?> imc = Class.forName("android.hardware.input.InputManager");
            Method gi = imc.getDeclaredMethod("getInstance");
            gi.setAccessible(true);
            Object im = gi.invoke(null);
            if (im != null) {
                Method inj = imc.getDeclaredMethod("injectInputEvent", android.view.InputEvent.class, int.class);
                inj.setAccessible(true);
                sInputManager = im;
                sInject = inj;
                log("inject via InputManager");
            }
        } catch (Throwable t) {
            first = t;
            log("InputManager path failed: " + root(t));
        }

        // 路径 2：InputManagerGlobal（Android 14 中 InputManager 的内部实现类）
        if (sInject == null) {
            try {
                Class<?> img = Class.forName("android.hardware.input.InputManagerGlobal");
                Method gi = img.getDeclaredMethod("getInstance");
                gi.setAccessible(true);
                Object im = gi.invoke(null);
                if (im != null) {
                    Method inj = img.getDeclaredMethod("injectInputEvent", android.view.InputEvent.class, int.class);
                    inj.setAccessible(true);
                    sInputManager = im;
                    sInject = inj;
                    log("inject via InputManagerGlobal");
                }
            } catch (Throwable t) {
                log("InputManagerGlobal path failed: " + root(t));
            }
        }

        // 路径 3：直接调用 IInputManager binder 接口
        if (sInject == null) {
            try {
                Class<?> sm = Class.forName("android.os.ServiceManager");
                Method getService = sm.getDeclaredMethod("getService", String.class);
                getService.setAccessible(true);
                Object binder = getService.invoke(null, "input");
                Class<?> stub = Class.forName("android.hardware.input.IInputManager$Stub");
                Method asInterface = stub.getDeclaredMethod("asInterface", android.os.IBinder.class);
                asInterface.setAccessible(true);
                Object iim = asInterface.invoke(null, binder);
                Class<?> iic = Class.forName("android.hardware.input.IInputManager");
                Method inj = iic.getDeclaredMethod("injectInputEvent", android.view.InputEvent.class, int.class);
                inj.setAccessible(true);
                sInputManager = iim;
                sInject = inj;
                log("inject via IInputManager binder");
            } catch (Throwable t) {
                log("IInputManager path failed: " + root(t));
            }
        }

        if (sInject == null) {
            throw new Exception("no injection path", first);
        }

        // MotionEvent.setDisplayId 是 @hide 方法，用于指定事件的目标逻辑显示。
        Method setDisplayId = null;
        try {
            setDisplayId = MotionEvent.class.getDeclaredMethod("setDisplayId", int.class);
            setDisplayId.setAccessible(true);
        } catch (Throwable t) {
            log("setDisplayId not found: " + t);
        }
        sSetDisplayId = setDisplayId;
        log("injection ready, setDisplayId=" + (setDisplayId != null));
    }

    /**
     * 构造并注入一个多点 MotionEvent。
     *
     * @param action   MotionEvent action（含 POINTER_DOWN/UP 的 index 编码）
     * @param ptrs     本次事件包含的全部指针（顺序即 pointer 数组顺序，
     *                 actionIndex 指的就是该顺序中的下标）
     * @param now      事件时间戳（uptimeMillis）
     * @param downTime 手势按下时间戳；0 表示用 now 填充（新手势）
     *
     * 注入参数：
     * <ul>
     *   <li>source = SOURCE_TOUCHSCREEN：声明为触摸屏事件；</li>
     *   <li>deviceId = 0：注入事件无真实设备，使用默认值；</li>
     *   <li>pressure/size：设备不上报压力，固定给 1.0/0.05，保证桌面/应用按正常
     *       手指触摸处理；</li>
     *   <li>injectInputEvent mode = 0 (ASYNC)：异步注入，不等待分发结果，保证
     *       高触摸采样率下不阻塞读取线程。</li>
     * </ul>
     */
    private static void send(int action, List<Ptr> ptrs, long now, long downTime) {
        int n = ptrs.size();
        if (n == 0) {
            return;
        }
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[n];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[n];
        for (int i = 0; i < n; i++) {
            Ptr p = ptrs.get(i);
            MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
            pp.id = p.id;
            pp.toolType = MotionEvent.TOOL_TYPE_FINGER;
            props[i] = pp;
            MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
            pc.x = p.x;
            pc.y = p.y;
            pc.pressure = 1.0f;
            pc.size = 0.05f;
            coords[i] = pc;
        }
        try {
            MotionEvent ev = MotionEvent.obtain(downTime == 0 ? now : downTime, now, action, n, props, coords,
                    0, 0, 1.0f, 1.0f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
            if (sSetDisplayId != null) {
                // 定向到 HDMI 逻辑显示：WM 会通过 mirror clone 输入窗口把事件
                // 转发给 PC 桌面（虚拟显示）上的真实窗口。
                sSetDisplayId.invoke(ev, sDisplayId);
            }
            sInject.invoke(sInputManager, ev, 0 /* INJECT_INPUT_EVENT_MODE_ASYNC */);
            ev.recycle();
        } catch (Throwable t) {
            // 注入失败通常意味着选中了错误路径/权限问题，记录但不中断触摸读取。
            log("inject error: " + t);
        }
    }

    // ============================ 平台查询辅助 ============================

    /**
     * 关闭 hidden API 限制：以 app_process 方式运行时类加载器属于应用域，
     * 反射访问 InputManager / MotionEvent.setDisplayId 等 @hide API 会被拦截。
     * {@code setHiddenApiExemptions(new String[]{"L"})} 表示豁免所有 L 开头签名。
     */
    private static void hiddenApiExemptions() {
        try {
            Class<?> vm = Class.forName("dalvik.system.VMRuntime");
            Method getRuntime = vm.getDeclaredMethod("getRuntime");
            getRuntime.setAccessible(true);
            Object rt = getRuntime.invoke(null);
            Method set = vm.getDeclaredMethod("setHiddenApiExemptions", String[].class);
            set.setAccessible(true);
            set.invoke(rt, (Object) new String[]{"L"});
            log("hidden api exemptions set");
        } catch (Throwable t) {
            log("hidden api exemptions failed: " + t);
        }
    }

    /**
     * 在 /proc/bus/input/devices 中查找外接触摸设备节点。
     * <p>
     * 文件按空行分块，每个块描述一个输入设备，例如：
     * <pre>
     * I: Bus=0003 Vendor=32d7 Product=0010 Version=0112
     * N: Name="ACDC TouchScreen"
     * H: Handlers=event11
     * B: ABS=260800000000003
     * </pre>
     *
     * @return /dev/input/eventN；找不到返回 null
     */
    private static String findTouchNode() {
        BufferedReader r = null;
        try {
            r = new BufferedReader(new InputStreamReader(new FileInputStream("/proc/bus/input/devices")));
            StringBuilder block = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) {
                if (line.trim().isEmpty()) {
                    String node = parseDeviceBlock(block.toString());
                    if (node != null) {
                        return node;
                    }
                    block.setLength(0);
                } else {
                    block.append(line).append('\n');
                }
            }
            // 处理文件末尾没有空行的最后一块。
            return parseDeviceBlock(block.toString());
        } catch (Throwable t) {
            log("findTouchNode: " + t);
            return null;
        } finally {
            try {
                if (r != null) {
                    r.close();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 解析一个设备块，判断是否为目标触摸设备并返回节点路径。
     * <p>
     * 同名设备有两个（触摸接口与鼠标兼容接口），必须用 ABS 能力位区分：
     * 触摸接口具备 ABS_MT_POSITION_X(53) 与 ABS_MT_TRACKING_ID(57)，
     * 鼠标兼容接口只有 ABS_X/ABS_Y。
     * <p>
     * B: ABS 的值是内核按 unsigned long 打印的位图（本机 64 位，一个 64-bit 字，
     * 低位在前）。这里取第一个 token 转 BigInteger 后按位测试，兼容高位被省略的
     * 十六进制写法（如 260800000000003）。
     */
    private static String parseDeviceBlock(String block) {
        if (!block.contains("N: Name=\"" + DEVICE_NAME + "\"")) {
            return null;
        }
        String event = null;
        String abs = null;
        for (String line : block.split("\n")) {
            if (line.startsWith("H: Handlers=")) {
                for (String h : line.substring("H: Handlers=".length()).trim().split("\\s+")) {
                    if (h.startsWith("event")) {
                        event = h;
                    }
                }
            } else if (line.startsWith("B: ABS=")) {
                abs = line.substring("B: ABS=".length()).trim();
            }
        }
        if (event == null || abs == null) {
            return null;
        }
        try {
            String[] toks = abs.split("\\s+");
            BigInteger low = new BigInteger(toks[0], 16);
            if (low.testBit(ABS_MT_POSITION_X) && low.testBit(ABS_MT_TRACKING_ID)) {
                return "/dev/input/" + event;
            }
        } catch (Throwable t) {
            log("parse ABS failed: " + t);
        }
        return null;
    }

    /**
     * 读取触摸设备原始坐标范围（用于把 0..max 映射到显示像素）。
     * 数据来源：{@code getevent -lp <node>} 输出的
     * "ABS_MT_POSITION_X : value 0, min 0, max 32767, ..." 行。
     *
     * @return {maxX, maxY}；解析失败返回 null（调用方保留默认 32767）
     */
    private static int[] readAbsRange(String node) {
        String out = exec("getevent -lp " + node);
        int maxX = -1;
        int maxY = -1;
        for (String line : out.split("\n")) {
            if (line.contains("ABS_MT_POSITION_X")) {
                maxX = parseMax(line);
            } else if (line.contains("ABS_MT_POSITION_Y")) {
                maxY = parseMax(line);
            }
        }
        if (maxX > 0 && maxY > 0) {
            return new int[]{maxX, maxY};
        }
        return null;
    }

    /** 从一行能力描述中提取 "max N"。 */
    private static int parseMax(String line) {
        Matcher m = Pattern.compile("max\\s+(\\d+)").matcher(line);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    /**
     * 把 PC 桌面所在的虚拟显示调整为 HDMI 逻辑分辨率，使镜像 1:1：
     * 画面铺满（无 letterbox 黑边），且触摸坐标直接对应显示像素，无需再换算偏移。
     * <p>
     * 电脑模式下该虚拟显示初始为 2880x1440（2:1），而 HDMI 为 2560x1600（16:10），
     * 不处理会导致显示不满和触摸偏差。命令等价于：
     * {@code wm size <hdmiW>x<hdmiH> -d <PC displayId>}。
     * <p>
     * 该设置在虚拟显示重建后是否需要重做取决于系统是否按 uniqueId 持久化，
     * 因此每次服务启动都会校验一次（幂等）。
     *
     * @return false 表示 PC 桌面显示尚未出现（还没进入电脑桌面），调用方应稍后重试；
     *         true 表示已完成校验或调整
     */
    private static boolean ensurePcDisplaySize(int hdmiW, int hdmiH) {
        int pc = findPcDisplayId();
        if (pc < 0) {
            log("PC display id not found");
            return false;
        }
        // 记录本次确认的 PC 显示 id，供 runService 周期性校验比对。
        sPcDisplayId = pc;
        int[] cur = displaySize(pc);
        if (cur != null && cur[0] == hdmiW && cur[1] == hdmiH) {
            log("PC display size ok " + hdmiW + "x" + hdmiH + " (id " + pc + ")");
            return true;
        }
        exec("wm size " + hdmiW + "x" + hdmiH + " -d " + pc);
        sleep(1200);
        int[] now = displaySize(pc);
        log("PC display resized to " + hdmiW + "x" + hdmiH + " (id " + pc + ", was "
                + (cur == null ? "?" : cur[0] + "x" + cur[1]) + ", now "
                + (now == null ? "?" : now[0] + "x" + now[1]) + ")");
        return true;
    }

    /**
     * 找到 PC 桌面所在逻辑显示 id。
     * <p>
     * 依次尝试三种策略，前一种失败才用下一种：
     * <ol>
     *   <li><b>按窗口查找（最可靠）</b>：解析 {@code dumpsys window windows}，
     *       定位包名为 {@code com.zui.desktoplauncher} 的 WorkLauncher 窗口块，
     *       取该窗口的 {@code mDisplayId}。即使桌面不在前台（用户在 PC 桌面里
     *       运行了浏览器、串流 App 等），WorkLauncher 窗口仍然存在于窗口列表中，
     *       所以不会因为焦点变化而失效——这正是旧实现“用几个小时突然失效”的原因；</li>
     *   <li><b>按虚拟显示 uniqueId</b>：PC 模式创建的虚拟显示 uniqueId 固定为
     *       {@code local:10000}，从 {@code dumpsys input} 的 Viewport 行取 displayId；</li>
     *   <li><b>按焦点（兼容旧逻辑）</b>：{@code dumpsys window displays} 中
     *       {@code mCurrentFocus} 包含 WorkLauncher 的 display 块。</li>
     * </ol>
     * 普通模式下没有这些特征，返回 -1。
     */
    private static int findPcDisplayId() {
        // 策略 1：扫描窗口列表，找桌面启动器窗口所在的 display。
        // 窗口块格式示例：
        //   Window #10 Window{a3ddce u0 com.zui.desktoplauncher/...WorkLauncher}:
        //     mDisplayId=6 rootTaskId=34 mSession=...
        String out = exec("dumpsys window windows");
        boolean inPcWindow = false;
        for (String line : out.split("\n")) {
            String s = line.trim();
            if (s.startsWith("Window #")) {
                // 进入新的窗口块：判断这个窗口是否属于 PC 桌面启动器。
                inPcWindow = s.contains("com.zui.desktoplauncher") || s.contains("WorkLauncher");
                continue;
            }
            if (inPcWindow && s.startsWith("mDisplayId=")) {
                Matcher m = Pattern.compile("mDisplayId=(\\d+)").matcher(s);
                if (m.find()) {
                    return Integer.parseInt(m.group(1));
                }
                // 该块没有 mDisplayId（异常输出），继续找下一个窗口块。
                inPcWindow = false;
            }
        }

        // 策略 2：PC 模式虚拟显示的 uniqueId 为 local:10000。
        // Viewport INTERNAL: displayId=6, uniqueId=local:10000, ...
        out = exec("dumpsys input");
        for (String line : out.split("\n")) {
            if (line.contains("uniqueId=local:10000")) {
                Matcher m = Pattern.compile("displayId=(\\d+)").matcher(line);
                if (m.find()) {
                    return Integer.parseInt(m.group(1));
                }
            }
        }

        // 策略 3：旧逻辑，仅在桌面处于前台时有效。
        out = exec("dumpsys window displays");
        int cur = -1;
        for (String line : out.split("\n")) {
            String s = line.trim();
            if (s.startsWith("Display: mDisplayId=")) {
                Matcher m = Pattern.compile("Display: mDisplayId=(\\d+)").matcher(s);
                cur = m.find() ? Integer.parseInt(m.group(1)) : -1;
            } else if (s.startsWith("mCurrentFocus=") && s.contains("WorkLauncher")) {
                return cur;
            }
        }
        return -1;
    }

    /**
     * 查询指定逻辑显示的当前尺寸（优先返回 override 尺寸）。
     * 解析 {@code wm size -d <id>}：
     * <pre>
     * Physical size: 2880x1440
     * Override size: 2560x1600
     * </pre>
     */
    private static int[] displaySize(int displayId) {
        String out = exec("wm size -d " + displayId);
        int[] override = null;
        int[] physical = null;
        for (String line : out.split("\n")) {
            String s = line.trim();
            if (s.startsWith("Override size:")) {
                override = parseWxH(s);
            } else if (s.startsWith("Physical size:")) {
                physical = parseWxH(s);
            }
        }
        return override != null ? override : physical;
    }

    /** 从字符串中提取 "WxH" 并转为 {W, H}。 */
    private static int[] parseWxH(String s) {
        Matcher m = Pattern.compile("(\\d+)x(\\d+)").matcher(s);
        return m.find() ? new int[]{Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))} : null;
    }

    /**
     * 动态解析 HDMI 逻辑显示（避免硬编码 displayId，重启/插拔后会变化）。
     * <p>
     * 步骤：
     * <ol>
     *   <li>{@code dumpsys SurfaceFlinger --display-id} 找到物理 HDMI 显示：
     *       行格式 "Display &lt;uniqueId&gt; (HWC display N): port=4 ... displayName="HDMI""，
     *       逻辑唯一 id 为 "local:&lt;uniqueId数字&gt;"；</li>
     *   <li>{@code dumpsys input} 的 InputReader 视口行：
     *       "Viewport EXTERNAL: displayId=2, uniqueId=local:..., port=4,
     *        orientation=0, logicalFrame=[0, 0, 2560, 1600]"；</li>
     *   <li>用 uniqueId 匹配，返回 {displayId, width, height}。</li>
     * </ol>
     * 之所以不按名称匹配 viewport，是因为内部屏与 HDMI 都可能是 EXTERNAL/INTERNAL
     * 类型，而 uniqueId 与物理显示一一对应，最可靠。
     *
     * @return {displayId, w, h}；未找到返回 null
     */
    private static int[] resolveHdmiDisplay() {
        String sf = exec("dumpsys SurfaceFlinger --display-id");
        String uid = null;
        Pattern p = Pattern.compile("^Display\\s+(\\d+)\\s+\\(HWC display \\d+\\):.*displayName=\"HDMI\"");
        for (String line : sf.split("\n")) {
            Matcher m = p.matcher(line.trim());
            if (m.find()) {
                uid = "local:" + m.group(1);
                break;
            }
        }
        if (uid == null) {
            log("HDMI uniqueId not found");
            return null;
        }
        String in = exec("dumpsys input");
        Pattern vp = Pattern.compile(
                "Viewport (?:INTERNAL|EXTERNAL): displayId=(\\d+), uniqueId=([^,]+), port=[^,]*,"
                        + " orientation=\\d+, logicalFrame=\\[(\\d+), (\\d+), (\\d+), (\\d+)\\]");
        for (String line : in.split("\n")) {
            String s = line.trim();
            if (!s.startsWith("Viewport ")) {
                continue;
            }
            Matcher m = vp.matcher(s);
            if (m.find() && uid.equals(m.group(2))) {
                int w = Integer.parseInt(m.group(5)) - Integer.parseInt(m.group(3));
                int h = Integer.parseInt(m.group(6)) - Integer.parseInt(m.group(4));
                if (w > 0 && h > 0) {
                    return new int[]{Integer.parseInt(m.group(1)), w, h};
                }
            }
        }
        log("HDMI viewport not found");
        return null;
    }

    // ============================ 熄屏唤醒 ============================

    /**
     * 唤醒状态轮询线程。
     * <p>
     * PC 模式下外接触摸设备被本服务 grab，wake_on_touch.sh 的 getevent 收不到事件，
     * 因此唤醒职责移交本服务。每 4 秒查询 dumpsys power 的 mWakefulness，
     * 开销可接受，且只在 PC 模式下运行（服务本身只在 PC 模式存活）。
     */
    private static void wakePoller() {
        while (true) {
            try {
                String out = exec("dumpsys power");
                sAwake = out.contains("mWakefulness=Awake");
            } catch (Throwable ignored) {
            }
            sleep(4000);
        }
    }

    /**
     * 点亮屏幕（异步执行，避免阻塞触摸读取线程）。
     * <p>
     * 使用 input 命令注入 KEYCODE_WAKEUP(224) —— 与 wake_on_touch.sh 验证过的
     * 方案一致；随后关闭 keyguard，保证唤醒后直接回到桌面。执行完毕后假定屏幕
     * 已点亮，主动置 sAwake=true，不必等下一轮轮询。
     */
    private static void wakeDevice() {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                exec("input keyevent 224");
                sleep(800);
                exec("wm dismiss-keyguard");
                sleep(1500);
                sAwake = true;
            }
        }, "waker");
        t.setDaemon(true);
        t.start();
    }

    // ============================ 通用工具 ============================

    /** 读取小端 16 位无符号整数。 */
    private static int u16(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8);
    }

    /** 读取小端 32 位有符号整数（TRACKING_ID=-1 依赖此处的符号扩展）。 */
    private static int s32(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8)
                | ((b[off + 2] & 0xff) << 16) | (b[off + 3] << 24);
    }

    /**
     * 以 root 身份同步执行 shell 命令并返回合并后的输出。
     * 用于 getprop/settings/dumpsys/wm/input 等一次性查询与操作。
     * 执行失败返回空字符串，调用方按“无结果”处理。
     */
    private static String exec(String cmd) {
        try {
            Process p = new ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) {
                sb.append(line).append('\n');
            }
            p.waitFor();
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    /** 忽略中断异常的 sleep。 */
    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    /**
     * 自检模式：打印设备节点、坐标范围、注入初始化结果、HDMI 显示、
     * PC 模式/唤醒状态与 grabber 路径，便于现场排障。不抓取设备、不注入事件。
     * 用法：{@code app_process /system/bin com.touchfwd.Main selftest}
     */
    private static void selftest() {
        log("selftest start");
        try {
            initInjection();
            log("inject init OK");
        } catch (Throwable t) {
            log("inject init FAIL: " + t);
        }
        String node = findTouchNode();
        log("node=" + node);
        if (node != null) {
            int[] rng = readAbsRange(node);
            log("range=" + (rng == null ? "null" : rng[0] + "x" + rng[1]));
        }
        String helper = System.getenv("TOUCHFWD_HELPER");
        if (helper == null || helper.length() == 0) {
            helper = "/data/adb/modules/keep_features/touchgrab";
        }
        if (!new java.io.File(helper).exists()) {
            helper = "/data/local/tmp/touchgrab";
        }
        log("helper=" + helper + " exists=" + new java.io.File(helper).exists());
        int[] d = resolveHdmiDisplay();
        log("hdmi=" + (d == null ? "null" : d[0] + " " + d[1] + "x" + d[2]));
        log("pc=" + inPcMode() + " awake=" + sAwake);
        log("selftest done");
    }

    /**
     * 写日志：追加到 /data/local/tmp/touchfwd.log，同时打印到 stdout
     * （由看门狗重定向丢弃）。文件超过 512KB 时轮转为 .old，避免无限增长。
     * 日志失败不影响主流程。
     */
    private static void log(String msg) {
        String line = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(new Date())
                + " [tfwd] " + msg;
        try {
            java.io.File f = new java.io.File(LOG);
            if (f.exists() && f.length() > 512 * 1024) {
                f.renameTo(new java.io.File(LOG + ".old"));
            }
            java.io.FileWriter w = new java.io.FileWriter(f, true);
            w.write(line + "\n");
            w.close();
        } catch (Throwable ignored) {
        }
        System.out.println(line);
    }
}
