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
 * PC 模式外接触摸转发服务。
 *
 * 背景：ZUI PC 模式下 InputReader 把外接 HDMI 触摸屏错误映射到内置屏(display 0)。
 * 方案：EVIOCGRAB 独占外接触摸节点，读取多点触摸事件，换算成 HDMI 逻辑显示坐标，
 *       通过 InputManager 注入到 HDMI 显示（该显示是 PC 桌面的镜像目标，WM 负责把
 *       触摸转发到 PC 桌面窗口）。
 *
 * 仅在 PC 模式运行；进程退出即释放 grab，原生触摸自动恢复。
 */
public final class Main {
    private static final String LOG = "/data/local/tmp/touchfwd.log";
    private static final String DEVICE_NAME = "ACDC TouchScreen";

    private static final int EV_SYN = 0;
    private static final int SYN_REPORT = 0;
    private static final int SYN_DROPPED = 3;
    private static final int EV_KEY = 1;
    private static final int BTN_TOUCH = 0x14a;
    private static final int EV_ABS = 3;
    private static final int ABS_MT_SLOT = 0x2f;
    private static final int ABS_MT_POSITION_X = 0x35;
    private static final int ABS_MT_POSITION_Y = 0x36;
    private static final int ABS_MT_TRACKING_ID = 0x39;

    private static volatile int sDisplayId = -1;
    private static volatile int sPanelW = 0;
    private static volatile int sPanelH = 0;
    private static volatile int sMaxX = 32767;
    private static volatile int sMaxY = 32767;
    private static volatile boolean sAwake = true;

    private static Object sInputManager;
    private static Method sInject;
    private static Method sSetDisplayId;

    private static long sLastSettingsCheck = 0;
    private static boolean sSettingPc = false;
    private static boolean sSizeEnsured = false;

    public static void main(String[] args) {
        try {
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

    // ---------------- service loop ----------------

    private static void runService() {
        log("service start (pid=" + android.os.Process.myPid() + ")");
        try {
            initInjection();
        } catch (Throwable t) {
            Throwable c = t instanceof java.lang.reflect.InvocationTargetException
                    ? ((java.lang.reflect.InvocationTargetException) t).getTargetException() : t;
            log("init injection failed: " + c);
            System.exit(2);
        }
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
            if (!inPcMode()) {
                log("PC mode off, exit");
                System.exit(0);
            }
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
            if (!sSizeEnsured) {
                if (!ensurePcDisplaySize(sPanelW, sPanelH)) {
                    sleep(1500);
                    continue;
                }
                sSizeEnsured = true;
            }
            if (reader != null && !reader.isAlive()) {
                log("reader died, exit for restart");
                System.exit(3);
            }
            if (reader == null) {
                String node = findTouchNode();
                if (node == null) {
                    log("touch node not found");
                    sleep(2000);
                    continue;
                }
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

    private static boolean inPcMode() {
        long now = SystemClock.uptimeMillis();
        if (now - sLastSettingsCheck > 5000) {
            sSettingPc = "1".equals(exec("cmd settings get system zui_pc_mode").trim());
            sLastSettingsCheck = now;
        }
        String prop = exec("getprop persist.sys.zui.pcmode").trim();
        return "1".equals(prop) || sSettingPc;
    }

    // ---------------- touch reader ----------------

    private static final class Ptr {
        final int id;
        float x;
        float y;

        Ptr(int id, float x, float y) {
            this.id = id;
            this.x = x;
            this.y = y;
        }
    }

    private static final class TouchReader extends Thread {
        private final String path;
        private final int[] slotId = new int[16];
        private final int[] slotX = new int[16];
        private final int[] slotY = new int[16];
        private final List<Ptr> sent = new ArrayList<Ptr>();
        private int curSlot = 0;
        private boolean changed = false;
        private boolean suppressGesture = false;
        private long downTime = 0;

        TouchReader(String path) {
            super("touch-reader");
            this.path = path;
            setDaemon(true);
            Arrays.fill(slotId, -1);
        }

        @Override
        public void run() {
            Process grabber = null;
            try {
                String helper = System.getenv("TOUCHFWD_HELPER");
                if (helper == null || helper.length() == 0) {
                    helper = "/data/adb/modules/keep_features/touchgrab";
                }
                if (!new java.io.File(helper).exists()) {
                    helper = "/data/local/tmp/touchgrab";
                }
                grabber = new ProcessBuilder(helper, path).start();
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
                    in.readFully(rec);
                    handle(rec);
                }
            } catch (Throwable t) {
                log("reader ended: " + t);
                if (!sent.isEmpty()) {
                    send(MotionEvent.ACTION_CANCEL, sent, SystemClock.uptimeMillis(), downTime);
                    sent.clear();
                }
                Main.sleep(500);
                System.exit(5);
            } finally {
                if (grabber != null) {
                    grabber.destroy();
                }
            }
        }

        private void handle(byte[] r) {
            int type = u16(r, 16);
            int code = u16(r, 18);
            int value = s32(r, 20);
            if (type == EV_ABS) {
                switch (code) {
                    case ABS_MT_SLOT:
                        if (value >= 0 && value < 16) {
                            curSlot = value;
                        }
                        break;
                    case ABS_MT_TRACKING_ID:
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
                        break;
                }
            } else if (type == EV_KEY && code == BTN_TOUCH) {
                // 以 tracking id 为准
            } else if (type == EV_SYN) {
                if (code == SYN_REPORT) {
                    if (changed) {
                        changed = false;
                        flush();
                    }
                } else if (code == SYN_DROPPED) {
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

        private void flush() {
            long now = SystemClock.uptimeMillis();
            List<Ptr> cur = new ArrayList<Ptr>();
            for (int i = 0; i < 16; i++) {
                if (slotId[i] >= 0) {
                    cur.add(new Ptr(i, mapX(slotX[i]), mapY(slotY[i])));
                }
            }

            if (suppressGesture) {
                sent.clear();
                sent.addAll(cur);
                if (cur.isEmpty()) {
                    suppressGesture = false;
                }
                return;
            }
            if (sent.isEmpty() && !cur.isEmpty() && !sAwake) {
                log("touch while asleep -> wake");
                suppressGesture = true;
                sent.addAll(cur);
                wakeDevice();
                return;
            }

            // 更新仍存在指针的坐标
            for (Ptr p : sent) {
                Ptr c = find(cur, p.id);
                if (c != null) {
                    p.x = c.x;
                    p.y = c.y;
                }
            }
            // 抬起的指针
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
            // 新增的指针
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
            // 滑动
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

        private Ptr find(List<Ptr> list, int id) {
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).id == id) {
                    return list.get(i);
                }
            }
            return null;
        }
    }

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

    // ---------------- injection ----------------

    private static Throwable root(Throwable t) {
        while (t.getCause() != null) {
            t = t.getCause();
        }
        return t;
    }

    private static void initInjection() throws Exception {
        Throwable first = null;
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
                sSetDisplayId.invoke(ev, sDisplayId);
            }
            sInject.invoke(sInputManager, ev, 0);
            ev.recycle();
        } catch (Throwable t) {
            log("inject error: " + t);
        }
    }

    // ---------------- platform helpers ----------------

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

    private static int parseMax(String line) {
        Matcher m = Pattern.compile("max\\s+(\\d+)").matcher(line);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    /**
     * 把 PC 桌面所在的虚拟显示调整为 HDMI 逻辑分辨率，
     * 使镜像为 1:1（无黑边，触摸坐标无需再做缩放换算）。
     * 返回 false 表示 PC 桌面显示还未出现，需稍后重试。
     */
    private static boolean ensurePcDisplaySize(int hdmiW, int hdmiH) {
        int pc = findPcDisplayId();
        if (pc < 0) {
            log("PC display id not found");
            return false;
        }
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

    private static int findPcDisplayId() {
        String out = exec("dumpsys window displays");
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

    private static int[] parseWxH(String s) {
        Matcher m = Pattern.compile("(\\d+)x(\\d+)").matcher(s);
        return m.find() ? new int[]{Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))} : null;
    }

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

    // ---------------- wake ----------------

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

    // ---------------- utils ----------------

    private static int u16(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8);
    }

    private static int s32(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8)
                | ((b[off + 2] & 0xff) << 16) | (b[off + 3] << 24);
    }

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

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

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
