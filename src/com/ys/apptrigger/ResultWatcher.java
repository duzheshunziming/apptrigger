package com.ys.apptrigger;

import android.os.FileObserver;
import android.os.Handler;
import android.os.SystemClock;

import java.io.File;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 结果目录监听（v0.18）：FileObserver 盯住共享结果目录，收到「有意义」的事件就让主线程去扫一次。
 *
 * 依据实测结论：
 * - FUSE 上在回调里 list() 会反过来发 OPEN/ACCESS/CLOSE_NOWRITE，必须忽略这些位，否则 25ms 一圈自激；
 * - 一次 atomic 写连发 6 个事件 → 20ms 去抖 + 200ms 最小间隔，把一串事件并成一次扫描；
 * - 进程被冻时事件不丢、解冻后按序补送；收到就重扫目录，拿到的是正确现状；
 * - 白名单 + FGS 下后台 / 熄屏也即时送达（实测 4~10ms）。
 *
 * v0.18 新增：
 * - 处理 IN_IGNORED（0x8000）：内核把 watch 摘了（FUSE 重挂等）→ 5s 后重挂 + 补扫一次；
 * - watcher 代数（gen）：旧 observer 的回调 / 旧的 restart 任务不许碰新 watcher；
 * - state() 给界面看：开 / 关 / 重启中。
 * - IN_Q_OVERFLOW（0x4000）在 AOSP FileObserver 里 wd=-1 会被丢掉，收不到 → 不做。
 *
 * 线程：start()/stop() 在主线程调；onEvent 在 FileObserver 自己的线程，只计数 + 把去抖任务丢回主 Handler。
 */
public final class ResultWatcher {
    /** 给界面看的状态 */
    public static final int STATE_OFF = 0;        // 没启动 / 启动失败
    public static final int STATE_ON = 1;         // 正在监听
    public static final int STATE_RESTARTING = 2; // 等 5s 重挂

    /** 有意义的事件位：CREATE/DELETE/CLOSE_WRITE/MOVED_FROM/MOVED_TO/MODIFY/ATTRIB/DELETE_SELF/MOVE_SELF */
    private static final int MEANINGFUL = FileObserver.CREATE | FileObserver.DELETE
            | FileObserver.CLOSE_WRITE | FileObserver.MOVED_FROM | FileObserver.MOVED_TO
            | FileObserver.MODIFY | FileObserver.ATTRIB
            | FileObserver.DELETE_SELF | FileObserver.MOVE_SELF;

    /** Linux inotify：watch 被内核摘掉（删监听对象、卸载、stopWatching 都会发）。FileObserver 没这个常量 */
    private static final int IN_IGNORED = 0x00008000;

    private static final long DEBOUNCE_MS = 20L;
    private static final long MIN_INTERVAL_MS = 200L;
    private static final long RESTART_DELAY_MS = 5000L;
    private static final long PROBLEM_LOG_MIN_MS = 30000L;

    public interface Listener {
        /** 主线程：目录里有变化，去扫一次 */
        void onDirEvent();

        /** 主线程：监听起不来 / 目录被删了（已节流，不会刷屏） */
        void onProblem(String msg);
    }

    private final File dir;
    private final Handler h;
    private final Listener listener;
    /** 被忽略的噪声事件计数（OPEN/ACCESS/CLOSE_NOWRITE，包括我们自己 list() 产生的） */
    private final AtomicInteger ignored = new AtomicInteger();

    private FileObserver observer;
    private boolean running;
    private boolean wantRunning;
    /** 当前有效 watcher 的代号；0 = 没有。每次 doStart() 自增，回调里核对 */
    private int curGen = 0;
    /** 每排一次 restart 自增；restart 任务到点核对 */
    private int restartSerial = 0;
    private int scheduledSerial = -1;
    private long lastNotifyAt = 0L;     // 主线程
    private long lastProblemAt = 0L;    // 主线程

    private final Runnable fire = new Runnable() {
        public void run() {
            long now = SystemClock.uptimeMillis();
            long wait = lastNotifyAt + MIN_INTERVAL_MS - now;
            if (wait > 0) {
                h.postDelayed(this, wait);
                return;
            }
            lastNotifyAt = now;
            if (listener != null) listener.onDirEvent();
        }
    };

    private final Runnable restartTask = new Runnable() {
        public void run() {
            // 旧代号的 restart 任务到点直接 return（别把新挂上的 watcher 又拆了）
            if (!wantRunning || scheduledSerial != restartSerial) return;
            stopWatchingOnly();
            if (doStart()) {
                if (listener != null) listener.onDirEvent();   // 重挂后补扫一次，漏掉的变化能补上
            } else {
                scheduleRestart();
            }
        }
    };

    public ResultWatcher(File dir, Handler h, Listener listener) {
        this.dir = dir;
        this.h = h;
        this.listener = listener;
    }

    /** 开始监听；目录不存在先试着建。失败会每 5s 自动重试，返回是否已挂上 */
    public boolean start() {
        wantRunning = true;
        if (doStart()) return true;
        scheduleRestart();
        return false;
    }

    public void stop() {
        wantRunning = false;
        restartSerial++;            // 让所有已排的 restart 任务失效
        h.removeCallbacks(fire);
        h.removeCallbacks(restartTask);
        stopWatchingOnly();
    }

    public boolean isRunning() {
        return running;
    }

    /** 给界面看的三态 */
    public int state() {
        if (running) return STATE_ON;
        if (wantRunning) return STATE_RESTARTING;
        return STATE_OFF;
    }

    /** 被忽略的噪声事件累计数（排查用） */
    public int ignoredCount() {
        return ignored.get();
    }

    private boolean doStart() {
        if (running) return true;
        if (!dir.isDirectory()) {
            if (!dir.mkdirs() || !dir.isDirectory()) {
                problem("目录不存在/建不了: " + dir);
                return false;
            }
        }
        final int myGen = ++curGen;
        try {
            FileObserver o = new FileObserver(dir, FileObserver.ALL_EVENTS) {
                @Override
                public void onEvent(int event, String path) {
                    handle(event, myGen);
                }
            };
            o.startWatching();
            observer = o;
            running = true;
            ignored.set(0);
            return true;
        } catch (Throwable t) {
            curGen = 0;
            problem("监听启动失败: " + t);
            return false;
        }
    }

    private void scheduleRestart() {
        if (!wantRunning) return;
        restartSerial++;
        scheduledSerial = restartSerial;
        h.removeCallbacks(restartTask);
        h.postDelayed(restartTask, RESTART_DELAY_MS);
    }

    private void stopWatchingOnly() {
        running = false;
        curGen = 0;                 // 旧 observer 的回调从这一刻起全部无效
        FileObserver o = observer;
        observer = null;
        if (o != null) {
            try {
                o.stopWatching();
            } catch (Throwable ignore) {
            }
        }
    }

    private void handle(int event, int myGen) {
        if (myGen != curGen || !wantRunning) return;   // 旧代号 watcher 的迟到事件 / 已经停了 → 忽略

        if ((event & IN_IGNORED) != 0) {
            // 内核把 watch 摘了（FUSE 重挂 / 被监听对象没了 / stopWatching）：
            // 主动 stop 时 wantRunning=false 上面就直接 return 了，走到这的都是意外失效
            running = false;
            curGen = 0;
            observer = null;
            problem("watcher 被内核摘了（IN_IGNORED）→ 5s 后重挂");
            scheduleRestart();
            return;
        }

        int f = event & 0xfff;
        if ((f & MEANINGFUL) == 0) {
            // OPEN / ACCESS / CLOSE_NOWRITE：自己 list() 也会触发，必须忽略，不然自激
            ignored.incrementAndGet();
            return;
        }
        if ((f & (FileObserver.DELETE_SELF | FileObserver.MOVE_SELF)) != 0) {
            // 目录本身被删/挪走：监听失效，扫一次（让上层报目录问题）并重挂
            scheduleRestart();
        }
        if (!h.hasCallbacks(fire)) h.postDelayed(fire, DEBOUNCE_MS);
    }

    private void problem(String msg) {
        long now = SystemClock.uptimeMillis();
        if (now - lastProblemAt < PROBLEM_LOG_MIN_MS) return;
        lastProblemAt = now;
        if (listener != null) listener.onProblem(msg);
    }
}
