package com.ys.apptrigger;

import android.content.Context;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;

import java.io.BufferedReader;
import java.io.InputStreamReader;

/**
 * 这个类不是在我们 App 的进程里跑的。
 * Shizuku 会用我们 APK 里的这份字节码，在它自己的 shell 进程（uid 2000）里 new 出来，
 * 所以这里能用 logcat 读系统事件缓冲区——普通 App 身份是读不到的。
 *
 * v0.18：除了 wm_set_resumed_activity（前台变化），还读
 * am_foreground_service_start / am_foreground_service_stop 里的
 * me.rerere.rikkahub/.service.ChatGenerationForegroundService（RikkaHub 生成中）。
 * 另给 App 侧一个 TX_QUERY_GEN：用 dumpsys 查一次当前是否在生成（初始状态用）。
 */
public class FgUserService extends Binder {

    /** 协议：1=启动并交来回调 binder，2=停止，3=查一次生成状态，16777115=Shizuku 的 destroy */
    static final int TX_START = 1;
    static final int TX_STOP = 2;
    static final int TX_QUERY_GEN = 3;
    static final int TX_DESTROY = 16777115;
    static final int CB_FG = 1;
    static final int CB_GEN = 2;

    /** 生成状态（和 ShizukuFg 里的枚举值一致） */
    static final int GEN_UNKNOWN = 0;
    static final int GEN_IDLE = 1;
    static final int GEN_GENERATING = 2;

    static final String RIKKA_PKG = "me.rerere.rikkahub";
    static final String GEN_SVC_NAME = "ChatGenerationForegroundService";

    private volatile Process proc;
    private volatile IBinder callback;

    public FgUserService() {
    }

    /** Shizuku v13 会优先用这个构造函数 */
    public FgUserService(Context context) {
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
        switch (code) {
            case TX_START:
                callback = data.readStrongBinder();
                startReader();
                return true;
            case TX_STOP:
                stopReader();
                return true;
            case TX_QUERY_GEN:
                if (reply != null) {
                    reply.writeNoException();
                    reply.writeInt(queryGenRunning() ? 1 : 0);
                }
                return true;
            case TX_DESTROY:
                stopReader();
                System.exit(0);
                return true;
            default:
                return false;
        }
    }

    private void startReader() {
        if (proc != null) return;
        long connectAt = System.currentTimeMillis();
        // v0.20：-v epoch（行首是 epoch 秒.毫秒）＋ App 侧按连接时刻裁掉历史事件。
        // -T 只从连接前 30 秒开始：实测这台机器（vivo / Android 16）上 -T 取「当前或几十秒内」的时间
        // 会立刻 Unexpected EOF，提前 30 秒以上才稳定；更早的缓冲一律由 isHistory() 丢弃。
        long from = connectAt / 1000L - 30L;
        try {
            proc = Runtime.getRuntime().exec(new String[]{
                    "/system/bin/sh", "-c",
                    "/system/bin/logcat -b events -v epoch -T " + from + ".000 -s wm_set_resumed_activity "
                            + "am_foreground_service_start am_foreground_service_stop"
            });
        } catch (Throwable t) {
            proc = null;
            return;
        }
        final Process p = proc;
        final long cutoffMs = connectAt;
        Thread t = new Thread(new Runnable() {
            public void run() {
                try {
                    BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (isHistory(line, cutoffMs)) continue;
                        String pkg = parse(line);
                        if (pkg != null) {
                            notifyApp(pkg);
                            continue;
                        }
                        int gen = parseGen(line);
                        if (gen >= 0) notifyGen(gen);
                    }
                } catch (Throwable ignore) {
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    private void stopReader() {
        Process p = proc;
        proc = null;
        callback = null;
        if (p != null) {
            try {
                p.destroy();
            } catch (Throwable ignore) {
            }
        }
    }

    /**
     * 行首是 epoch 秒.毫秒（-v epoch）。早于连接时刻的整行丢掉——连接时 logcat 会把缓冲里的历史吐出来，
     * 重放会让「进入目标 App / 生成开始结束」假触发。不是「时间戳 + 空格」格式的行（如
     * "--------- beginning of events"）同样丢掉。
     */
    static boolean isHistory(String line, long cutoffMs) {
        int n = line.length();
        int i = 0;
        while (i < n && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) i++;
        if (i >= n) return true;
        int j = i;
        while (j < n) {
            char c = line.charAt(j);
            if ((c >= '0' && c <= '9') || c == '.') j++;
            else break;
        }
        if (j == i || j >= n || line.charAt(j) != ' ') return true;
        try {
            double sec = Double.parseDouble(line.substring(i, j));
            return (long) (sec * 1000.0) < cutoffMs;
        } catch (Throwable t) {
            return true;
        }
    }

    /** 从 "… I wm_set_resumed_activity: [0,pkg/.Act,reason]" 里抠包名 */
    static String parse(String line) {
        int tag = line.indexOf("wm_set_resumed_activity");
        if (tag < 0) return null;
        int a = line.indexOf('[', tag);
        if (a < 0) return null;
        int c1 = line.indexOf(',', a);
        if (c1 < 0) return null;
        int c2 = line.indexOf(',', c1 + 1);
        if (c2 < 0) return null;
        String comp = line.substring(c1 + 1, c2).trim();
        int slash = comp.indexOf('/');
        if (slash <= 0) return null;
        return comp.substring(0, slash);
    }

    /**
     * 解析 am_foreground_service_start / stop：
     * "… am_foreground_service_start: [0,me.rerere.rikkahub/.service.ChatGenerationForegroundService,1,…]"
     * 只认 RikkaHub 的生成服务（别的 FGS 不管）。返回 -1 表示不是我们要的。
     */
    static int parseGen(String line) {
        boolean start = line.contains("am_foreground_service_start");
        boolean stop = line.contains("am_foreground_service_stop");
        if (!start && !stop) return -1;
        if (!line.contains(RIKKA_PKG + "/.service." + GEN_SVC_NAME)) return -1;
        return start ? GEN_GENERATING : GEN_IDLE;
    }

    /** 查一次 RikkaHub 现在是不是正在生成（用 dumpsys 看 ChatGenerationForegroundService 是否 isForeground） */
    private boolean queryGenRunning() {
        Process p = null;
        try {
            p = Runtime.getRuntime().exec(new String[]{
                    "/system/bin/sh", "-c",
                    "/system/bin/dumpsys activity services " + RIKKA_PKG
            });
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line;
            boolean inGen = false;
            boolean fg = false;
            while ((line = r.readLine()) != null) {
                if (line.contains("ServiceRecord")) {
                    inGen = line.contains(GEN_SVC_NAME);
                    if (inGen) fg = false;
                    continue;
                }
                if (inGen && line.contains("isForeground=true")) fg = true;
            }
            try {
                p.waitFor();
            } catch (Throwable ignore) {
            }
            return fg;
        } catch (Throwable t) {
            return false;
        } finally {
            if (p != null) {
                try {
                    p.destroy();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    private void notifyApp(String pkg) {
        IBinder cb = callback;
        if (cb == null) return;
        Parcel d = null;
        try {
            d = Parcel.obtain();
            d.writeString(pkg);
            cb.transact(CB_FG, d, null, IBinder.FLAG_ONEWAY);
        } catch (Throwable ignore) {
        } finally {
            if (d != null) d.recycle();
        }
    }

    private void notifyGen(int st) {
        IBinder cb = callback;
        if (cb == null) return;
        Parcel d = null;
        try {
            d = Parcel.obtain();
            d.writeInt(st);
            cb.transact(CB_GEN, d, null, IBinder.FLAG_ONEWAY);
        } catch (Throwable ignore) {
        } finally {
            if (d != null) d.recycle();
        }
    }
}
