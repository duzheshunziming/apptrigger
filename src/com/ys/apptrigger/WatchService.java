package com.ys.apptrigger;

import com.ys.kit.Logs;

import android.app.AlarmManager;
import android.app.AppOpsManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;

import rikka.shizuku.Shizuku;

/**
 * 前台服务（v0.17）：只做「事件入口 + 扫描触发」，状态机全在 CommandCoordinator。
 *
 * 事件：Shizuku 前台事件 / 3 秒轮询兜底 / 亮灭屏 / 熄屏宽限闹钟 / wakeup 闹钟 /
 * 结果目录扫描（前台变化、亮屏、重建、Shizuku 重连、**目录监听 ResultWatcher 事件**；
 * 亮屏兜底扫描：在途 4s（监听没挂上时 1s）、无在途 30s；熄屏停周期扫描，但目录事件照样收）。
 *
 * 熄屏语义（§4.7）：grace≥0 无条件设 awayAt 并排 awayAt+grace 闹钟；grace=-1 不排。
 */
public class WatchService extends Service {
    static final String CH_ID = "watch";
    static final int NID = 1001;
    static final long POLL_MS = 3000L;

    /** 给界面看：服务到底死没死（进程被杀时静态量自然归 false） */
    static volatile boolean alive = false;
    /** 给闹钟接收器 / 其它组件用：当前在跑的服务实例 */
    static volatile WatchService inst;

    /** v0.18：等 RikkaHub 生成结束的最长时间（一次性闹钟硬上限） */
    static final long GEN_CAP_MS = 40L * 60L * 1000L;

    /** 给界面看目录监听状态：0 关 / 1 开 / 2 重启中 */
    static int watcherState() {
        WatchService s = inst;
        if (s == null || s.watcher == null) return ResultWatcher.STATE_OFF;
        return s.watcher.state();
    }

    private Handler h;
    private UsageStatsManager usm;
    private SharedPreferences sp;
    private OperationJournal journal;
    private CommandCoordinator coord;
    /** v0.17：结果目录监听（回执的主通知源）；起不来就退回轮询 */
    private ResultWatcher watcher;

    private long lastCheck;
    private String lastFg;
    /** 这一轮「离开」的起点（宽限倒计时 / 熄屏闹钟共用） */
    private long awayAt;
    private int leftMinLogged = -1;
    private boolean seeded;
    private long offAt;
    private boolean screenOn = true;
    private String notifText = "";
    /** v0.18：宽限到点时 RikkaHub 还在生成 → 等它结束再收（见 requestDown） */
    private boolean pendingDown = false;
    /** 等待周期 token：40 分钟上限闹钟到点要核对它 */
    private int waitToken = 0;

    private final CommandCoordinator.Listener coordListener = new CommandCoordinator.Listener() {
        public void onChanged() {
            updateNotif(notifText());
            scheduleScan();
        }

        public void onStorageProblem(String msg) {
            updateNotif("结果目录不可读写：去开「所有文件访问权限」");
        }
    };

    private final Runnable tick = new Runnable() {
        public void run() {
            try {
                poll();
            } catch (Throwable t) {
                Logs.add("✗ 轮询出错: " + t);
            }
            if (screenOn && !ShizukuFg.connected && sp.getBoolean("pollfallback", true))
                h.postDelayed(this, POLL_MS);
        }
    };

    /** 亮屏时离开目标 App 的宽限到点检查（事件通道不一定会再给前台事件，必须自己定时） */
    private final Runnable awayTask = new Runnable() {
        public void run() {
            if (!screenOn) return;
            long graceMs = sp.getInt("grace", 5) * 60000L;
            String target = sp.getString("target", "");
            if (graceMs < 0 || awayAt == 0 || target.equals(lastFg)) return;
            long now = System.currentTimeMillis();
            long leftMs = graceMs - (now - awayAt);
            if (leftMs <= 0) {
                // v0.20（C 规则）：亮屏下到期，但前台来源不可用（Shizuku 断、轮询关）→ 状态未知不能推断已离开，
                // 不 down，保留 awayAt，等下一次可靠的前台事件（applyFg 里 leftMs<=0 就收）
                boolean fgKnown = ShizukuFg.connected || sp.getBoolean("pollfallback", true);
                if (!fgKnown) {
                    Logs.add("亮屏宽限到点，但前台来源不可用（Shizuku 断、轮询关）→ 不 down，保留倒计时等可靠事件");
                    updateNotif(notifText());
                    return;
                }
                awayAt = 0;
                requestDown("离开满 " + (graceMs / 60000L) + " 分钟");
                updateNotif(notifText());
            } else {
                scheduleAwayTask();
            }
        }
    };

    /** 亮屏兜底扫描（回执主通知源是目录监听）：在途 4s（监听没挂上 1s），否则 30s */
    private final Runnable scanTick = new Runnable() {
        public void run() {
            if (!screenOn) return;
            if (coord != null) coord.scanNow("周期扫描");
            scheduleScan();
        }
    };

    private final BroadcastReceiver screenRx = new BroadcastReceiver() {
        public void onReceive(Context c, Intent i) {
            String a = i.getAction();
            if (Intent.ACTION_SCREEN_ON.equals(a)) onScreenOn();
            else if (Intent.ACTION_SCREEN_OFF.equals(a)) onScreenOff();
        }
    };

    static void start(Context c) {
        c.startForegroundService(new Intent(c, WatchService.class));
    }

    static void stop(Context c) {
        c.stopService(new Intent(c, WatchService.class));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        inst = this;
        Logs.setFile(new java.io.File(ResultScanner.LOG_FILE));
        sp = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
        usm = (UsageStatsManager) getSystemService(Context.USAGE_STATS_SERVICE);
        h = new Handler(Looper.getMainLooper());

        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        NotificationChannel ch = new NotificationChannel(CH_ID, "应用跟随", NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
        startForeground(NID, buildNotif("启动中"));
        Logs.add("服务启动 · v" + version() + " · 目标 " + sp.getString("target", "（未选）")
                + " · 宽限 " + sp.getInt("grace", 5) + " 分钟"
                + " · 看门狗 " + (sp.getBoolean("watchdog", true) ? "开" : "关")
                + " · 轮询兜底 " + (sp.getBoolean("pollfallback", true) ? "开" : "关")
                + " · 通道 " + ShizukuFg.status);
        alive = true;
        if (sp.getBoolean("watchdog", true)) WatchdogJobService.ensure(this);

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        screenOn = pm != null && pm.isInteractive();

        journal = new OperationJournal(this);
        coord = new CommandCoordinator(this, h, journal, coordListener);
        coord.setScreenOn(screenOn);
        coord.init();
        coord.onSettingsChanged();   // 把 grace 设置同步成 wakeLockMode（可能 gen+1）

        // v0.17：目录监听（FileObserver）当回执的主通知源
        watcher = new ResultWatcher(new java.io.File(ResultScanner.SHARED_DIR), h,
                new ResultWatcher.Listener() {
                    public void onDirEvent() {
                        if (coord != null) coord.scanNow("目录事件");
                        scheduleScan();
                    }

                    public void onProblem(String msg) {
                        Logs.add("✗ 目录监听没挂上: " + msg + "（先靠轮询兜底）");
                    }
                });
        boolean watchOk = watcher.start();
        Logs.add(watchOk ? "目录监听已启动（FileObserver）→ 回执不等轮询"
                : "✗ 目录监听启动失败 → 退回轮询（在途 1s）");

        // Shizuku 事件通道：有就用（零轮询），没有就退回去轮询
        try {
            Shizuku.addBinderReceivedListenerSticky(new Shizuku.OnBinderReceivedListener() {
                public void onBinderReceived() {
                    ShizukuFg.start(WatchService.this);
                }
            }, h);
            Shizuku.addBinderDeadListener(new Shizuku.OnBinderDeadListener() {
                public void onBinderDead() {
                    ShizukuFg.onBinderDead();
                }
            }, h);
            ShizukuFg.start(this);
        } catch (Throwable t) {
            Logs.add("✗ Shizuku 初始化失败（继续用轮询）: " + t);
        }

        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        registerReceiver(screenRx, f);

        // 首次查询回看一小时：服务刚起来时如果目标 App 已经在前台，也能立刻认出来
        lastCheck = System.currentTimeMillis() - 3600000L;
        if (screenOn) {
            h.post(tick);
            scheduleScan();
        } else {
            onScreenOff();
        }
        updateNotif(notifText());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (h != null) h.removeCallbacksAndMessages(null);
        try {
            unregisterReceiver(screenRx);
        } catch (Throwable ignore) {
        }
        cancelDownAlarm();
        cancelGenCapAlarm();
        if (watcher != null) watcher.stop();
        if (coord != null) coord.destroy();
        alive = false;
        inst = null;
        Logs.add("WatchService 停止");
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent i) {
        return null;
    }

    /** 卡片被划掉时系统会先叫这个，再考虑杀进程；趁还能动，排一个自恢复闹钟 */
    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (sp != null && sp.getBoolean("enabled", false) && sp.getBoolean("watchdog", true)) {
            Logs.add("卡片被划掉，2 秒后尝试自恢复");
            scheduleRestart(this, 2000);
        }
        super.onTaskRemoved(rootIntent);
    }

    /** 用闹钟把自己重新叫起来（闹钟触发后的前台服务启动不受后台限制） */
    static void scheduleRestart(Context c, long delayMs) {
        try {
            AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            Intent i = new Intent(c, RestartReceiver.class);
            i.setAction(RestartReceiver.ACTION_RESTART);
            PendingIntent pi = PendingIntent.getBroadcast(c, 2, i,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            long at = System.currentTimeMillis() + delayMs;
            boolean canExact = true;
            if (android.os.Build.VERSION.SDK_INT >= 31) canExact = am.canScheduleExactAlarms();
            if (canExact) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            } else {
                am.setAlarmClock(new AlarmManager.AlarmClockInfo(at, null), pi);
            }
            Logs.add("已排 " + (delayMs / 1000) + " 秒后的自恢复闹钟");
        } catch (Throwable t) {
            Logs.add("✗ 排自恢复闹钟失败: " + t);
        }
    }

    // ---------- 亮屏 / 灭屏 ----------

    private void onScreenOff() {
        screenOn = false;
        h.removeCallbacks(tick);
        h.removeCallbacks(scanTick);
        cancelAwayTask();
        if (coord != null) coord.setScreenOn(false);
        long graceMs = sp.getInt("grace", 5) * 60000L;
        long now = System.currentTimeMillis();
        offAt = now;

        if (graceMs < 0) {
            cancelDownAlarm();
            updateNotif("已熄屏（只拉不停，不排闹钟）");
            Logs.add("熄屏 · 不再查询（只拉不停，不排闹钟）");
            return;
        }
        if (pendingDown) {
            cancelDownAlarm();
            updateNotif("已熄屏，等 RikkaHub 生成结束再收 mcps");
            Logs.add("熄屏 · 正在等 RikkaHub 生成结束 → 不排宽限闹钟（40 分钟上限闹钟仍在）");
            return;
        }
        // v0.20：desired 已经是 DOWN 且 phase 已是 STOPPED → 没什么可收的，不排宽限闹钟（免得空响唤醒）
        if (coord != null && journal != null) {
            OperationJournal.Authority a = journal.authority();
            if (CommandCoordinator.DOWN.equals(a.desired)
                    && CommandCoordinator.STOPPED.equals(coord.phase())) {
                cancelDownAlarm();
                updateNotif("已熄屏（desired 已是 DOWN，不排闹钟）");
                Logs.add("熄屏 · desired 已是 DOWN 且 phase=STOPPED，不排宽限闹钟");
                return;
            }
        }
        // §4.7：熄屏时无条件设 awayAt（若 0 设 now）并排 awayAt+grace 闹钟（不看 phase）
        if (awayAt == 0) awayAt = now;
        long due = awayAt + graceMs;
        if (due < now + 1000L) due = now + 1000L;
        scheduleDownAlarm(due);
        long left = Math.max(0, (due - now) / 1000L);
        updateNotif("已熄屏，" + left + " 秒后收 mcps");
        Logs.add("熄屏 · 不再查询；排了 " + left + " 秒后收 mcps 的闹钟（离开已过 "
                + ((now - awayAt) / 1000L) + " 秒）");
    }

    private void onScreenOn() {
        screenOn = true;
        cancelDownAlarm();
        // v0.20：不再无条件 awayAt=0（那会让离开倒计时从头算）。亮屏只补采样一次，
        // 只有确认目标 App 在前台才清 awayAt（applyFg 里做）；不在就保留原倒计时
        h.removeCallbacks(tick);
        long now = System.currentTimeMillis();
        if (offAt > 0 && offAt < now) {
            lastCheck = offAt;
        } else {
            lastCheck = now - 5000L;
        }
        offAt = 0;
        if (coord != null) {
            coord.setScreenOn(true);
            coord.scanNow("亮屏补读");
        }
        if (ShizukuFg.connected) {
            Logs.add("亮屏 · 事件通道在，补查一次");
            try {
                poll();
            } catch (Throwable t) {
                Logs.add("✗ 补查出错: " + t);
            }
        } else if (sp.getBoolean("pollfallback", true)) {
            Logs.add("亮屏 · 事件通道没连上，恢复 3 秒轮询");
            h.post(tick);
        } else {
            Logs.add("亮屏 · 通道没连上，而轮询兜底是关的 → 现在没人看前台了");
        }
        // 保留着离开倒计时时，接着排到点检查（来源不可用到点也不会误 down，见 awayTask）
        if (awayAt > 0) scheduleAwayTask();
        scheduleScan();
    }

    /** 熄屏宽限闹钟到点（DownReceiver → 这里） */
    void handleGraceExpired() {
        int graceMin = sp.getInt("grace", 5);
        if (graceMin < 0) {
            Logs.add("熄灭宽限闹钟到点，但宽限=-1（只拉不停）→ 不收回");
            return;
        }
        Logs.add("熄屏宽限到点（闹钟）→ " + (isChatGenerating() ? "RikkaHub 还在生成，等结束" : "desired=DOWN"));
        requestDown("熄屏宽限到点（闹钟）");
        updateNotif(notifText());
    }

    private PendingIntent downAlarmIntent() {
        Intent i = new Intent(this, DownReceiver.class);
        i.setAction(DownReceiver.ACTION_DOWN_ALARM);
        return PendingIntent.getBroadcast(this, 1, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private void scheduleDownAlarm(long at) {
        try {
            AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, downAlarmIntent());
        } catch (Throwable t) {
            Logs.add("✗ 排闹钟失败: " + t);
        }
    }

    private void cancelDownAlarm() {
        try {
            AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
            am.cancel(downAlarmIntent());
        } catch (Throwable ignore) {
        }
    }

    // ---------- v0.18：RikkaHub 生成中，宽限到点先不收 ----------

    private boolean isChatGenerating() {
        return ShizukuFg.chatGen == ShizukuFg.GEN_GENERATING;
    }

    /** 该 down 的时刻统一走这里：RikkaHub 还在生成就等它结束（最长 40 分钟） */
    private void requestDown(String reason) {
        if (isChatGenerating()) {
            enterGenWait(reason);
            return;
        }
        if (coord != null) coord.setDesired(CommandCoordinator.DOWN, reason);
    }

    private void enterGenWait(String reason) {
        if (pendingDown) return;
        pendingDown = true;
        waitToken++;
        Logs.add("宽限到点（" + reason + "）但 RikkaHub 还在生成 → 等生成结束再收（最长 "
                + (GEN_CAP_MS / 60000L) + " 分钟）");
        scheduleGenCapAlarm(waitToken);
        updateNotif(notifText());
    }

    /** 结束/撤销等待：token 自增让旧闹钟作废（同时取消闹钟） */
    private void clearGenWait(boolean cancelAlarm) {
        pendingDown = false;
        waitToken++;
        if (cancelAlarm) cancelGenCapAlarm();
    }

    /** logcat 事件通道：RikkaHub 生成状态变了（IDLE / GENERATING）。在 binder 线程回调，丢回主线程处理 */
    void onGenEvent(final int st) {
        if (h == null) return;
        h.post(new Runnable() {
            public void run() {
                onGenEventMain(st);
            }
        });
    }

    private void onGenEventMain(int st) {
        if (st == ShizukuFg.GEN_IDLE && pendingDown) {
            Logs.add("RikkaHub 生成结束 → 立刻 down（宽限之前已经过了）");
            clearGenWait(true);
            if (coord != null) coord.setDesired(CommandCoordinator.DOWN, "RikkaHub 生成结束");
        }
        updateNotif(notifText());
    }

    /** 40 分钟上限闹钟到点（GenCapReceiver → 这里）：校验等待仍有效（pending + token）才强制 down */
    void handleGenCap(int token) {
        if (!pendingDown || token != waitToken) {
            Logs.add("生成上限闹钟到点但等待周期已变（token " + token + " ≠ " + waitToken + "）→ 忽略");
            return;
        }
        Logs.add(isChatGenerating()
                ? "等 RikkaHub 生成满 " + (GEN_CAP_MS / 60000L) + " 分钟 → 放弃等待，强制 down"
                : "生成上限闹钟到点（已不在生成）→ down");
        clearGenWait(false);
        if (coord != null) coord.setDesired(CommandCoordinator.DOWN, "生成等待上限 " + (GEN_CAP_MS / 60000L) + " 分钟");
        updateNotif(notifText());
    }

    private PendingIntent genCapPi(int token) {
        Intent i = new Intent(this, GenCapReceiver.class);
        i.setAction(GenCapReceiver.ACTION_GEN_CAP);
        if (token >= 0) i.putExtra(GenCapReceiver.EXTRA_TOKEN, token);
        return PendingIntent.getBroadcast(this, 5, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private void scheduleGenCapAlarm(int token) {
        try {
            AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,
                    System.currentTimeMillis() + GEN_CAP_MS, genCapPi(token));
        } catch (Throwable t) {
            Logs.add("✗ 排生成上限闹钟失败: " + t);
        }
    }

    private void cancelGenCapAlarm() {
        try {
            AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
            am.cancel(genCapPi(-1));
        } catch (Throwable ignore) {
        }
    }

    // ---------- 核心 ----------

    private void poll() {
        if (!screenOn) return;             // 熄屏时绝不查
        if (!usageGranted()) {
            updateNotif("缺「使用情况访问」权限");
            return;
        }

        long now = System.currentTimeMillis();
        String fg = null;
        UsageEvents ev = usm.queryEvents(lastCheck, now);
        if (ev != null) {
            UsageEvents.Event e = new UsageEvents.Event();
            while (ev.hasNextEvent()) {
                ev.getNextEvent(e);
                if (e.getEventType() == UsageEvents.Event.ACTIVITY_RESUMED) {
                    fg = e.getPackageName();
                }
            }
        }
        lastCheck = now;
        seeded = true;

        if (fg == null) fg = lastFg;
        applyFg(fg);
    }

    /** 前台变化：轮询和 Shizuku 事件通道共用；期望状态交给 Coordinator */
    private void applyFg(String fg) {
        String target = sp.getString("target", "");
        int graceMin = sp.getInt("grace", 5);
        long graceMs = graceMin * 60000L;
        if (target.isEmpty()) {
            updateNotif("还没选目标 App");
            return;
        }
        long now = System.currentTimeMillis();
        boolean changed = !equal(fg, lastFg);
        lastFg = fg;
        if (changed) {
            Logs.add("前台 → " + (fg == null ? "（读不到）" : fg)
                    + (target.equals(fg) ? "  ◀ 目标 App" : ""));
            if (coord != null) coord.scanNow("前台变化");
        }

        if (target.equals(fg)) {
            awayAt = 0;
            leftMinLogged = -1;
            cancelAwayTask();
            if (pendingDown) {
                // 回到目标 App：撤销还在等生成结束的 down，之后 stop 事件到也不许再 down
                Logs.add("回到目标 App → 撤销待执行的 down（不再等生成结束）");
                clearGenWait(true);
            }
            if (coord != null) {
                coord.onTargetForeground(changed ? "进入目标 App" : "目标 App 已在前台");
            }
            updateNotif(notifText());
        } else {
            if (graceMs < 0) {             // 宽限 = -1：只拉起，永不收回
                cancelAwayTask();
                if (changed) updateNotif("不在目标 App（设了只拉不停）");
                return;
            }
            String desired = journal.authority().desired;
            if (awayAt == 0 && !pendingDown && CommandCoordinator.UP.equals(desired)) {
                awayAt = now;
                leftMinLogged = -1;
                Logs.add("离开目标 App（前台 " + fg + "），宽限 " + graceMin + " 分钟，到点自动收");
            }
            if (awayAt > 0) {
                long leftMs = graceMs - (now - awayAt);
                if (leftMs <= 0) {
                    awayAt = 0;
                    cancelAwayTask();
                    requestDown("离开满 " + graceMin + " 分钟");
                    updateNotif(notifText());
                } else {
                    int leftMin = (int) (leftMs / 60000L);
                    if (leftMin != leftMinLogged) {
                        leftMinLogged = leftMin;
                        if (leftMin > 0) Logs.add("宽限剩余 " + leftMin + " 分（前台 " + fg + "）");
                    }
                    scheduleAwayTask();
                    updateNotif(notifText());
                }
            }
        }
    }

    private void scheduleAwayTask() {
        if (h == null) return;
        h.removeCallbacks(awayTask);
        if (!screenOn || awayAt == 0) return;
        long graceMs = sp.getInt("grace", 5) * 60000L;
        if (graceMs < 0) return;
        long delay = awayAt + graceMs - System.currentTimeMillis();
        if (delay < 20L) delay = 20L;
        h.postDelayed(awayTask, delay);
    }

    private void cancelAwayTask() {
        if (h != null) h.removeCallbacks(awayTask);
    }

    // ---------- 事件通道（Shizuku）回调 ----------

    /** UserService 从 logcat 读到一条 wm_set_resumed_activity（在 binder 线程回调，丢回主线程处理） */
    void onFgEvent(final String pkg) {
        if (h == null) return;
        h.post(new Runnable() {
            public void run() {
                onFgEventMain(pkg);
            }
        });
    }

    private void onFgEventMain(String pkg) {
        if (!screenOn) return;
        if (pkg == null || pkg.isEmpty()) return;
        try {
            applyFg(pkg);
        } catch (Throwable t) {
            Logs.add("✗ 处理事件出错: " + t);
        }
    }

    /** 通道连上就停轮询；断了就恢复 */
    void onEventChannelChanged(boolean on) {
        h.removeCallbacks(tick);
        if (on) {
            Logs.add("事件通道连上 → 停掉轮询");
            if (screenOn) {
                if (seeded) lastCheck = System.currentTimeMillis() - 5000L;
                try {
                    poll();
                } catch (Throwable t) {
                    Logs.add("✗ 补查出错: " + t);
                }
                if (coord != null) coord.scanNow("Shizuku 重连");
            }
        } else {
            if (pendingDown) {
                // v0.18：Shizuku 断了就收不到 stop 事件 → 不等了，按老逻辑 down
                Logs.add("Shizuku 断了收不到生成结束 → 不等了，按老逻辑 down");
                clearGenWait(true);
                if (coord != null) coord.setDesired(CommandCoordinator.DOWN, "Shizuku 断线，不等生成");
                updateNotif(notifText());
            }
            if (screenOn && sp.getBoolean("pollfallback", true)) {
                Logs.add("事件通道没了 → 回到 3 秒轮询");
                h.post(tick);
            } else {
                Logs.add("事件通道没了，轮询兜底关着 → 现在没人看前台了");
            }
        }
    }

    /** 界面里切了「轮询兜底」开关 */
    void onPollFallbackChanged() {
        h.removeCallbacks(tick);
        if (!screenOn || ShizukuFg.connected) return;
        if (sp.getBoolean("pollfallback", true)) {
            lastCheck = System.currentTimeMillis() - 5000L;
            h.post(tick);
        }
    }

    /** 界面改了宽限 / 目标 App 之后调 */
    void onSettingsChanged() {
        if (coord != null) coord.onSettingsChanged();
        // 熄屏状态下宽限改了：重排闹钟
        if (!screenOn) {
            long graceMs = sp.getInt("grace", 5) * 60000L;
            if (graceMs < 0) {
                cancelDownAlarm();
            } else if (awayAt > 0) {
                long now = System.currentTimeMillis();
                long due = awayAt + graceMs;
                if (due < now + 1000L) due = now + 1000L;
                scheduleDownAlarm(due);
            }
        } else {
            if (ShizukuFg.connected) {
                try {
                    poll();
                } catch (Throwable t) {
                    Logs.add("✗ 补查出错: " + t);
                }
            } else if (sp.getBoolean("pollfallback", true)) {
                h.removeCallbacks(tick);
                lastCheck = System.currentTimeMillis() - 5000L;
                h.post(tick);
            }
        }
        scheduleScan();
        scheduleAwayTask();
    }

    /** 界面里切了「空闲兜底扫描」开关：按新设置重排 */
    void onScanSwitchChanged() {
        scheduleScan();
    }

    /** 界面「手动测试 up/down」 */
    void manualDesired(String desired, String reason) {
        if (coord != null) coord.manualDesired(desired, reason);
    }

    /** wakeup 闹钟到了（WakeReceiver → 这里） */
    void onWakeupAlarm() {
        if (coord != null) coord.onWakeupCheck();
        scheduleScan();
    }

    // ---------- 扫描调度 ----------

    /** 兜底扫描：有目录监听时在途放宽到 4s（正常靠事件，秒级内到），没挂上才退回 1s */
    private void scheduleScan() {
        if (h == null) return;
        h.removeCallbacks(scanTick);
        if (!screenOn) return;
        boolean watchOk = watcher != null && watcher.isRunning();
        long delay;
        if (coord != null && coord.hasPending()) {
            delay = watchOk ? 4000L : 1000L;
        } else {
            // 空闲兜底扫描可关（界面开关 idlescan）；关了就连 30s 都不扫，只靠目录事件和其它触发点
            if (!sp.getBoolean("idlescan", true)) return;
            delay = 30000L;
        }
        h.postDelayed(scanTick, delay);
    }

    private static boolean equal(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    private boolean usageGranted() {
        try {
            AppOpsManager a = (AppOpsManager) getSystemService(Context.APP_OPS_SERVICE);
            if (a == null) return false;
            int mode = a.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), getPackageName());
            if (mode == AppOpsManager.MODE_ALLOWED) return true;
            return getPackageManager().checkPermission("android.permission.PACKAGE_USAGE_STATS", getPackageName())
                    == PackageManager.PERMISSION_GRANTED && mode == AppOpsManager.MODE_DEFAULT;
        } catch (Throwable t) {
            return false;
        }
    }

    private String version() {
        try {
            String v = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            return v == null ? "?" : v;
        } catch (Throwable t) {
            return "?";
        }
    }

    private String notifText() {
        if (coord == null) return "启动中";
        if (CommandCoordinator.storageChecked && !CommandCoordinator.storageOk)
            return "结果目录不可读写：去开「所有文件访问权限」";
        return coord.describe();
    }

    // ---------- 通知 ----------

    private Notification buildNotif(String text) {
        Intent it = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CH_ID)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle("应用跟随")
                .setContentText(text)
                .setOngoing(true)
                .setShowWhen(false)
                .setContentIntent(pi)
                .build();
    }

    private void updateNotif(String text) {
        if (text == null) text = "";
        if (text.equals(notifText)) return;
        notifText = text;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            nm.notify(NID, buildNotif(text));
        } catch (Throwable ignore) {
        }
    }
}
