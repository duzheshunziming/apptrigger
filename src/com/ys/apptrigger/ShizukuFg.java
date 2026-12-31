package com.ys.apptrigger;

import com.ys.kit.Logs;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;

import rikka.shizuku.Shizuku;

/**
 * 事件通道的 App 侧：把 UserService 绑起来，收「前台换成谁」和「RikkaHub 是否在生成」。
 * 连上了就不轮询；断了自动回轮询。
 * v0.18：加 chatGen 生成状态（UNKNOWN / IDLE / GENERATING），断线 = UNKNOWN（不是 IDLE）。
 */
public final class ShizukuFg {
    static volatile boolean connected = false;
    static volatile boolean binding = false;
    static volatile String status = "未启动";

    /** RikkaHub 生成状态：UNKNOWN = 不知道（没连上 / 还没查）、IDLE、GENERATING */
    static final int GEN_UNKNOWN = FgUserService.GEN_UNKNOWN;
    static final int GEN_IDLE = FgUserService.GEN_IDLE;
    static final int GEN_GENERATING = FgUserService.GEN_GENERATING;
    static volatile int chatGen = GEN_UNKNOWN;
    private static final Object GEN_LOCK = new Object();
    /** 每收到一条生成事件就自增；dumpsys 初始查询回来时拿它判断「这期间有没有来过新事件」 */
    private static int genEventSeq = 0;

    private ShizukuFg() {}

    /** UserService 回调到我们进程的接收器 */
    private static final Binder CALLBACK = new Binder() {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            if (code == FgUserService.CB_FG) {
                String pkg = data.readString();
                WatchService s = WatchService.inst;
                if (s != null) s.onFgEvent(pkg);
                return true;
            }
            if (code == FgUserService.CB_GEN) {
                int st = data.readInt();
                onGenEvent(st);
                return true;
            }
            return false;
        }
    };

    /** logcat 事件通道来的生成状态 */
    private static void onGenEvent(int st) {
        int old;
        synchronized (GEN_LOCK) {
            genEventSeq++;
            old = chatGen;
            chatGen = st;
        }
        if (old != st) {
            Logs.add(st == GEN_GENERATING ? "RikkaHub 开始生成（FGS 起）"
                    : "RikkaHub 生成结束（FGS 停，所有对话都完了）");
            WatchService s = WatchService.inst;
            if (s != null) s.onGenEvent(st);
        }
    }

    /**
     * 刚连上时用 dumpsys 查询一次初始状态（防竞态：先起 logcat 监听再查；
     * 查询期间收到过事件（genEventSeq 变了）就丢掉查询结果，以事件为准）。
     */
    private static void queryGenState(final IBinder service) {
        final int seqAtStart;
        synchronized (GEN_LOCK) { seqAtStart = genEventSeq; }
        new Thread(new Runnable() {
            public void run() {
                int st;
                Parcel d = Parcel.obtain();
                Parcel r = Parcel.obtain();
                try {
                    service.transact(FgUserService.TX_QUERY_GEN, d, r, 0);
                    r.readException();
                    st = r.readInt() != 0 ? GEN_GENERATING : GEN_IDLE;
                } catch (Throwable t) {
                    Logs.add("✗ 查询 RikkaHub 生成状态失败: " + t);
                    return;
                } finally {
                    d.recycle();
                    r.recycle();
                }
                int old;
                boolean applied;
                synchronized (GEN_LOCK) {
                    applied = genEventSeq == seqAtStart;
                    old = chatGen;
                    if (applied) chatGen = st;
                }
                if (!applied) {
                    Logs.add("初始生成状态查询被丢弃（期间来了新事件，以事件为准）");
                    return;
                }
                if (old != st) {
                    Logs.add("RikkaHub 初始生成状态 → " + (st == GEN_GENERATING ? "生成中" : "空闲"));
                    WatchService s = WatchService.inst;
                    if (s != null) s.onGenEvent(st);
                }
            }
        }, "genQuery").start();
    }

    private static void setGenUnknown() {
        synchronized (GEN_LOCK) {
            genEventSeq++;
            chatGen = GEN_UNKNOWN;
        }
    }

    private static final ServiceConnection CONN = new ServiceConnection() {
        public void onServiceConnected(ComponentName name, IBinder service) {
            binding = false;
            try {
                Parcel d = Parcel.obtain();
                d.writeStrongBinder(CALLBACK);
                service.transact(FgUserService.TX_START, d, null, IBinder.FLAG_ONEWAY);
                d.recycle();
                connected = true;
                status = "已连接";
                Logs.add("Shizuku 事件通道已连接（UserService 已起）");
                WatchService s = WatchService.inst;
                if (s != null) s.onEventChannelChanged(true);
                // 监听已经起来了，再查一次初始状态（查回来之前如果事件先到，以事件为准）
                queryGenState(service);
            } catch (Throwable t) {
                connected = false;
                status = "启动失败: " + t;
                Logs.add("✗ Shizuku UserService 启动失败: " + t);
            }
        }

        public void onServiceDisconnected(ComponentName name) {
            connected = false;
            binding = false;
            status = "已断开";
            setGenUnknown();
            Logs.add("Shizuku 事件通道断开，回轮询");
            WatchService s = WatchService.inst;
            if (s != null) s.onEventChannelChanged(false);
        }
    };

    /** 试着连；连不上不抛异常，只是回轮询 */
    static void start(Context ctx) {
        if (connected || binding) return;
        try {
            if (!Shizuku.pingBinder()) {
                status = "Shizuku 没在跑";
                Logs.add("Shizuku 没在跑 → 先用轮询");
                return;
            }
            if (Shizuku.isPreV11()) {
                status = "Shizuku 版本太老";
                Logs.add("Shizuku 版本太老，不支持 UserService");
                return;
            }
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                status = "没授权（去 App 里点授权）";
                Logs.add("Shizuku 没给授权 → 先用轮询");
                return;
            }
            binding = true;
            status = "连接中…";
            Logs.add("正在绑 Shizuku UserService（fgwatch）…");
            Shizuku.UserServiceArgs args = new Shizuku.UserServiceArgs(
                    new ComponentName(ctx.getPackageName(), FgUserService.class.getName()))
                    .daemon(false)
                    .processNameSuffix("fgwatch")
                    .debuggable(false)
                    .version(1);
            Shizuku.bindUserService(args, CONN);
        } catch (Throwable t) {
            binding = false;
            connected = false;
            status = "异常: " + t;
            Logs.add("✗ Shizuku 绑定异常: " + t);
        }
    }

    static void stop(Context ctx) {
        try {
            Shizuku.UserServiceArgs args = new Shizuku.UserServiceArgs(
                    new ComponentName(ctx.getPackageName(), FgUserService.class.getName()))
                    .daemon(false)
                    .processNameSuffix("fgwatch")
                    .debuggable(false)
                    .version(1);
            Shizuku.unbindUserService(args, CONN, true);
        } catch (Throwable ignore) {
        }
        connected = false;
        binding = false;
        status = "已手动断开";
        setGenUnknown();
        Logs.add("手动断开事件通道");
    }

    /** Shizuku 的 binder 死了（重启手机、Shizuku 被杀） */
    static void onBinderDead() {
        connected = false;
        binding = false;
        status = "Shizuku 服务没了";
        setGenUnknown();
        Logs.add("Shizuku binder 断开，回轮询");
        WatchService s = WatchService.inst;
        if (s != null) s.onEventChannelChanged(false);
    }

    static boolean hasPermission() {
        try {
            return Shizuku.pingBinder()
                    && !Shizuku.isPreV11()
                    && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }
}
