package com.ys.apptrigger;

import com.ys.kit.Logs;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;

import java.util.List;
import java.util.UUID;

/**
 * 命令协调器：v0.16 状态机的全部逻辑（DESIGN §3 / §4 / §5 / §8 / §9）。
 *
 * 只在主线程调用（WatchService 的 Handler 主 looper、广播接收器、MainActivity）。
 *
 * 核心原则：不是让每条命令恰好执行一次，而是让系统在重复、延迟、重建等情况下
 * 最终收敛到正确的期望状态（desired + wakeLockMode）。
 */
public final class CommandCoordinator {
    public static final String UP = OperationJournal.UP;
    public static final String DOWN = OperationJournal.DOWN;
    public static final String LOCKED = OperationJournal.LOCKED;
    public static final String UNLOCKED = OperationJournal.UNLOCKED;

    public static final String STOPPED = "STOPPED";
    public static final String STARTING = "STARTING";
    public static final String RUNNING = "RUNNING";
    public static final String STOPPING = "STOPPING";
    public static final String UNKNOWN = "UNKNOWN";
    public static final String ERROR = "ERROR";

    static final long TIMEOUT_MS = 11000L;
    static final long OP_MAX_LIFE_MS = 90000L;
    static final long MAINT_MIN_INTERVAL_MS = 30000L;
    static final long ERROR_RETRY_MIN_MS = 10000L;
    /** 失败的那次 attempt=1/2/3 对应下一次等待 5s/15s/60s；attempt>=4 → ERROR */
    static final long[] RETRY_DELAY_MS = {5000L, 15000L, 60000L};
    /** v0.20：ERROR 状态下的独立重试链（每次只试一次）：第 1/2/3/4+ 次失败后等 60/120/240/300s */
    static final long[] ERROR_RETRY_DELAY_MS = {60000L, 120000L, 240000L, 300000L};
    /** v0.20：up 回执 12（进程在保护期内还在冷启动）/ 22（刚起的进程到点未就绪）都保持 STARTING */
    static final int EXIT_STARTING = 12;
    static final int EXIT_START_TIMEOUT = 22;

    /** 给界面看：共享目录（结果目录）能不能读写；storageChecked=false 表示还没自查过 */
    public static volatile boolean storageOk = true;
    public static volatile boolean storageChecked = false;

    public interface Listener {
        /** 状态/通知有变化 */
        void onChanged();
        /** 共享目录权限/读写出问题 */
        void onStorageProblem(String msg);
    }

    static final class Pending {
        String opId, kind, baseId, script;
        int attempt;
        /** 真实派发时刻（opMaxLife 用） */
        long dispatchTime;
        /** 8s 超时的基准（熄屏冻结时往后平移） */
        long timeoutBase;
        /** 熄屏冻结起点；0 = 没冻 */
        long frozenAt;
    }

    private final Context ctx;
    private final Handler h;
    private final OperationJournal journal;
    private final Listener listener;

    private String phase = UNKNOWN;
    private Pending pending;
    private OperationJournal.Retry retry;
    /** v0.20：ERROR 后的自动重试计划（持久化在 journal） */
    private OperationJournal.ErrorRetry errRetry;
    /** 唤醒锁是否已确认符合期望（重建后置 false） */
    private boolean wakeLockSatisfied = false;
    private long lastMaintenanceAt = 0;
    private long lastErrorAt = 0;
    private boolean screenOn = true;
    private boolean mirrorOk = false;
    private long lastStorageLogAt = 0;

    private final Runnable timeoutTask = new Runnable() {
        public void run() {
            if (pending == null || !screenOn) return;
            long elapsed = System.currentTimeMillis() - pending.timeoutBase;
            if (elapsed < TIMEOUT_MS - 50) {
                armTimeout();
                return;
            }
            onPendingTimeout("回执 8s 超时");
        }
    };

    private final Runnable wakeTick = new Runnable() {
        public void run() {
            onWakeupCheck();
        }
    };

    public CommandCoordinator(Context ctx, Handler h, OperationJournal journal, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.h = h;
        this.journal = journal;
        this.listener = listener;
    }

    // ---------- 生命周期 ----------

    /** 服务创建 / 重建（§4.1 行 19） */
    public void init() {
        phase = UNKNOWN;
        pending = null;
        wakeLockSatisfied = false;
        lastMaintenanceAt = 0;
        retry = journal.retry();
        errRetry = journal.errorRetry();
        OperationJournal.Authority a = journal.authority();
        Logs.add("协调器初始化（服务重建）· 期望 " + a.desired + " · " + a.wakeLockMode + " · gen " + a.generation);

        // CREATED：没进入发送，按未发送处理
        for (OperationJournal.Entry e : journal.unfinished()) {
            if (OperationJournal.CREATED.equals(e.status)) {
                Logs.add("重建：CREATED 未发送 op=" + e.opId + " → SUPERSEDED");
                journal.markSuperseded(e.opId);
            }
        }
        // 重建镜像（覆盖，即使损坏/丢失）
        writeMirrorOk("初始化重建镜像");
        // 扫目录补读（先不 reconcile，等恢复完）
        scanResults("重建补读", false);
        // 收尾：COMPLETED 补状态处理；DISPATCHED 无回执视作未收到
        for (OperationJournal.Entry e : journal.unfinished()) {
            if (OperationJournal.COMPLETED.equals(e.status)) {
                Logs.add("重建：补走 COMPLETED 处理 op=" + e.opId);
                applyLateConservative(e.kind, e.exitCode);
                journal.markProcessed(e.opId);
                ResultScanner.deleteFiles(e.opId);
            } else if (OperationJournal.DISPATCHED.equals(e.status)) {
                Logs.add("重建：DISPATCHED 无回执 op=" + e.opId + " → SUPERSEDED（交给 reconcile 兜底）");
                journal.markSuperseded(e.opId);
            }
        }
        checkRetryChain();
        scheduleNextWake();
        reconcile();
        notifyChanged();
    }

    public void destroy() {
        cancelTimeout();
        cancelWakeTimers();
    }

    /** 设置变化（宽限 → wakeLockMode 可能变）时调（§4.1 行 20 / §4.9） */
    public void onSettingsChanged() {
        int grace = ctx.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE).getInt("grace", 5);
        String want = grace < 0 ? UNLOCKED : LOCKED;
        OperationJournal.Authority a = journal.authority();
        if (!a.wakeLockMode.equals(want)) {
            OperationJournal.Authority b = journal.updateAuthority(a.desired, want);
            Logs.add("wakeLockMode: " + a.wakeLockMode + " → " + want + "（gen " + b.generation + "）· 设置变化");
            wakeLockSatisfied = false;
            lastMaintenanceAt = 0;  // 允许立刻做补偿
            writeMirrorOk("wakeLockMode 变更");
        }
        reconcile();
        notifyChanged();
    }

    public void setScreenOn(boolean on) {
        if (screenOn == on) return;
        screenOn = on;
        long now = System.currentTimeMillis();
        if (pending != null) {
            if (!on) {
                pending.frozenAt = now;
                cancelTimeout();
            } else {
                if (pending.frozenAt > 0) {
                    pending.timeoutBase += now - pending.frozenAt;
                    pending.frozenAt = 0;
                }
                long elapsed = now - pending.timeoutBase;
                if (elapsed >= TIMEOUT_MS - 50) h.post(timeoutTask);
                else armTimeout();
            }
        }
        scheduleNextWake();
    }

    // ---------- 外部事件 ----------

    /** 目标 App 进前台（§4.1 行 1/2/3/4） */
    public void onTargetForeground(String reason) {
        long now = System.currentTimeMillis();
        if (ERROR.equals(phase) && now - lastErrorAt >= ERROR_RETRY_MIN_MS) {
            phase = UNKNOWN;
            clearRetry();
            clearErrorRetryState();
            Logs.add("目标重新进前台 → ERROR 复位，再给一轮");
        }
        setDesiredInternal(UP, reason);
        reconcile();
    }

    /** 要求期望状态变成 DOWN（离开满宽限 / 熄屏闹钟） */
    public void setDesired(String desired, String reason) {
        setDesiredInternal(desired, reason);
        reconcile();
    }

    /** 界面里手动测试用 */
    public void manualDesired(String desired, String reason) {
        if (ERROR.equals(phase)) {
            phase = UNKNOWN;
            clearErrorRetryState();
        }
        setDesiredInternal(desired, reason);
        reconcile();
    }

    private void setDesiredInternal(String desired, String reason) {
        OperationJournal.Authority a = journal.authority();
        if (a.desired.equals(desired)) return;
        OperationJournal.Authority b = journal.updateAuthority(desired, a.wakeLockMode);
        Logs.add("desired: " + a.desired + " → " + desired + "（gen " + b.generation + "）· " + reason);
        // 期望变了，旧的重试链作废
        clearRetry();
        clearErrorRetryState();
        if (ERROR.equals(phase)) phase = UNKNOWN;
        writeMirrorOk("desired 变更");
        scheduleNextWake();
        notifyChanged();
    }

    // ---------- 回执扫描 ----------

    /** 扫目录、处理回执、然后 reconcile；可随时调（事件驱动 / 周期兜底） */
    public void scanNow(String why) {
        scanResults(why, true);
        if (pending == null) {
            long now = System.currentTimeMillis();
            if ((retry != null && retry.nextAttemptAt <= now) || needsCompensation()) reconcile();
        }
    }

    private void scanResults(String why, boolean reconcileAfter) {
        List<ResultScanner.Result> results = ResultScanner.scanRaw();
        if (results == null) {
            onStorageBroken("扫描失败（" + why + "）");
            return;
        }
        if (storageChecked && !storageOk) {
            storageOk = true;
            Logs.add("结果目录恢复正常（" + why + "）");
        }
        storageChecked = true;
        boolean any = false;
        for (ResultScanner.Result r : results) {
            try {
                if (processResult(r)) any = true;
            } catch (Throwable t) {
                Logs.add("✗ 处理回执出错 op=" + r.opId + ": " + t);
            }
        }
        if (any && reconcileAfter) reconcile();
    }

    /** 处理一个结果文件；按 §5.2 顺序：COMPLETED commit → 状态转换 → PROCESSED commit → 删文件 */
    private boolean processResult(ResultScanner.Result r) {
        OperationJournal.Entry e = journal.findByOpId(r.opId);
        if (e == null) {
            Logs.add("发现未知 opId 的结果文件: " + r.opId + "（忽略并删除）");
            ResultScanner.deleteFiles(r.opId);
            return false;
        }
        if (OperationJournal.PROCESSED.equals(e.status)) {
            ResultScanner.deleteFiles(r.opId);   // 崩溃点：PROCESSED 后没删掉的
            return false;
        }
        Integer exit = trustedExit(r);
        String detail = "err=" + r.err + " exit=" + r.exitCode + (r.errMsg.isEmpty() ? "" : " errmsg=" + r.errMsg);
        journal.markCompleted(r.opId, exit);

        boolean isPending = pending != null && pending.opId.equals(r.opId);
        if (isPending) {
            Pending p = pending;
            pending = null;
            cancelTimeout();
            Logs.add("回执 " + r.opId + "（" + detail + "）");
            applyReceipt(p.kind, p.attempt, p.baseId, exit, detail);
            journal.markProcessed(r.opId);
            ResultScanner.deleteFiles(r.opId);
            scheduleNextWake();
            notifyChanged();
            return true;
        }

        // 迟到 / 重复 / 重建后补处理
        Logs.add("迟到回执 " + r.opId + "（" + e.kind + " · " + e.status + " · " + detail + "）");
        if (pending == null) applyLateConservative(e.kind, exit);
        else Logs.add("在途操作不受影响（不改 pending）");
        journal.markProcessed(r.opId);
        ResultScanner.deleteFiles(r.opId);
        scheduleNextWake();
        notifyChanged();
        return true;
    }

    /** err 必须是 -1 且 exit_code 存在才算可信；否则返回 null（不得判成功） */
    private static Integer trustedExit(ResultScanner.Result r) {
        if (r.err == null || r.err.intValue() != -1) return null;
        return r.exitCode;
    }

    /** 在途操作的回执 → 状态转换（§4.4 / §4.5 / §4.9） */
    private void applyReceipt(String kind, int attempt, String baseId, Integer exit, String detail) {
        if (exit != null && exit.intValue() == 4) {
            Logs.add(kind + " STALE(4)：视为未执行 → reconcile 兜底");
            if ("up".equals(kind) || "down".equals(kind)) {
                phase = UNKNOWN;
                clearRetry();
            } else if ("lock".equals(kind) || "unlock".equals(kind)) {
                wakeLockSatisfied = false;
                lastMaintenanceAt = System.currentTimeMillis();
            }
            return;
        }
        OperationJournal.Authority a = journal.authority();
        if ("up".equals(kind)) {
            if (exit != null && exit.intValue() == 0) {
                clearRetry();
                clearErrorRetryState();
                if (UP.equals(a.desired)) {
                    phase = RUNNING;
                    Logs.add("✓ up 成功 → RUNNING");
                } else {
                    phase = UNKNOWN;
                    Logs.add("up 成功但 desired=DOWN → 准备发 down");
                }
            } else {
                // v0.20：12（进程在 25s 保护期内）/ 22（本次刚起的进程到点未就绪）都只说明「还在启动」，
                // 保持 STARTING 走下一轮退避；21 等才进 UNKNOWN
                boolean stillStarting = exit != null
                        && (exit.intValue() == EXIT_STARTING || exit.intValue() == EXIT_START_TIMEOUT);
                Logs.add("✗ up 未就绪（" + detail + "）" + (stillStarting ? " → 保持 STARTING" : ""));
                handleUpDownFailure("up", attempt, baseId, stillStarting);
            }
        } else if ("down".equals(kind)) {
            if (exit != null && exit.intValue() == 0) {
                clearRetry();
                clearErrorRetryState();
                if (DOWN.equals(a.desired)) {
                    phase = STOPPED;
                    Logs.add("✓ down 成功 → STOPPED");
                } else {
                    phase = UNKNOWN;
                    Logs.add("down 成功但 desired=UP → 准备发 up");
                }
            } else {
                Logs.add("✗ down 失败（" + detail + "）");
                handleUpDownFailure("down", attempt, baseId, false);
            }
        } else if ("status".equals(kind)) {
            if (exit == null) {
                phase = UNKNOWN;
                Logs.add("✗ status 失败/回执不可信 → UNKNOWN");
            } else if (exit.intValue() == 0) {
                phase = RUNNING;
                Logs.add("status → RUNNING");
            } else if (exit.intValue() == 3) {
                phase = STOPPED;
                Logs.add("status → STOPPED");
            } else if (exit.intValue() == 10) {
                phase = UNKNOWN;
                Logs.add("status exit=10（进程在但未就绪）→ UNKNOWN");
            } else {
                phase = UNKNOWN;
                Logs.add("status exit=" + exit + " → UNKNOWN");
            }
        } else if ("lock".equals(kind) || "unlock".equals(kind)) {
            boolean ok = exit != null && exit.intValue() == 0;
            String want = "lock".equals(kind) ? LOCKED : UNLOCKED;
            if (ok) {
                wakeLockSatisfied = want.equals(a.wakeLockMode);
                Logs.add("✓ " + kind + " 成功" + (wakeLockSatisfied ? "" : "，但模式已变 → 待重做"));
            } else {
                wakeLockSatisfied = false;
                Logs.add("✗ " + kind + " 失败（" + detail + "）→ 30s 后 reconcile 再补");
            }
            lastMaintenanceAt = System.currentTimeMillis();
        }
    }

    /** 迟到回执的保守校正（只在没有在途操作时做；§8） */
    private void applyLateConservative(String kind, Integer exit) {
        if (pending != null) return;
        if (exit != null && exit.intValue() == 4) return;
        OperationJournal.Authority a = journal.authority();
        boolean ok = exit != null && exit.intValue() == 0;
        if ("up".equals(kind)) {
            if (ok) {
                if (UP.equals(a.desired)) {
                    if (!RUNNING.equals(phase)) {
                        phase = RUNNING;
                        Logs.add("迟到回执校正 → RUNNING");
                    }
                } else if (!STOPPED.equals(phase)) {
                    phase = UNKNOWN;
                }
            }
        } else if ("down".equals(kind)) {
            if (ok) {
                if (DOWN.equals(a.desired)) phase = STOPPED;
                else phase = UNKNOWN;
            }
        } else if ("status".equals(kind)) {
            if (exit == null) {
                // 保守：不动
            } else if (exit.intValue() == 0) phase = RUNNING;
            else if (exit.intValue() == 3) phase = STOPPED;
            else phase = UNKNOWN;
        } else if ("lock".equals(kind) || "unlock".equals(kind)) {
            String want = "lock".equals(kind) ? LOCKED : UNLOCKED;
            if (ok && want.equals(a.wakeLockMode)) wakeLockSatisfied = true;
        }
    }

    // ---------- reconcile（§4.2） ----------

    public void reconcile() {
        if (pending != null) {
            scheduleNextWake();
            return;
        }
        long now = System.currentTimeMillis();
        checkRetryChain();
        if (ERROR.equals(phase) && retry != null) clearRetry();

        // v0.20：ERROR 由自己的独立重试计划驱动（定时器到点重查状态，不盲目发 up）
        if (ERROR.equals(phase)) {
            if (errRetry == null) {
                Logs.add("ERROR 但还没有重试计划 → 补一份");
                enterErrorState();
            } else {
                maybeRunErrorRetry();
            }
            if (ERROR.equals(phase)) {
                scheduleNextWake();
                notifyChanged();
                return;
            }
        }

        if (retry != null && retry.nextAttemptAt > now) {
            scheduleNextWake();
            return;
        }
        if (!mirrorOk) {
            if (!writeMirrorOk("reconcile 补写镜像")) {
                scheduleNextWake();
                return;
            }
        }

        // WakeLock 补偿（维护操作，不改 phase；§4.9）
        if (needsCompensation()) {
            if (now - lastMaintenanceAt >= MAINT_MIN_INTERVAL_MS) {
                String aMode = journal.authority().wakeLockMode;
                startOp(LOCKED.equals(aMode) ? "lock" : "unlock", "唤醒锁补偿");
                return;
            }
            scheduleNextWake();
            return;
        }

        OperationJournal.Authority a = journal.authority();
        if (UP.equals(a.desired)) {
            if (STOPPED.equals(phase) || UNKNOWN.equals(phase)) {
                startOp("up", "desired=UP");
            } else if (RUNNING.equals(phase) && retry != null) {
                clearRetry();
            }
        } else {
            if (RUNNING.equals(phase) || UNKNOWN.equals(phase)) {
                startOp("down", "desired=DOWN");
            } else if (STOPPED.equals(phase) && retry != null) {
                clearRetry();
            }
        }
        scheduleNextWake();
        notifyChanged();
    }

    private boolean needsCompensation() {
        OperationJournal.Authority a = journal.authority();
        if (LOCKED.equals(a.wakeLockMode)) {
            // LOCKED：desired=UP 才补锁（desired=DOWN 时等 down 去放锁）
            return !wakeLockSatisfied && UP.equals(a.desired);
        }
        // UNLOCKED：不知道实际状态就无条件放（幂等）
        return !wakeLockSatisfied;
    }

    private void checkRetryChain() {
        if (retry == null) return;
        OperationJournal.Authority a = journal.authority();
        boolean ok = (UP.equals(a.desired) && "up".equals(retry.kind))
                || (DOWN.equals(a.desired) && "down".equals(retry.kind));
        if (!ok) {
            Logs.add("丢弃旧重试链（" + retry.kind + " 与 desired=" + a.desired + " 不一致）");
            clearRetry();
        }
    }

    private void clearRetry() {
        retry = null;
        journal.clearRetry();
    }

    // ---------- 发命令 ----------

    private boolean startOp(String kind, String reason) {
        if (pending != null) return false;
        OperationJournal.Authority a = journal.authority();
        if (!mirrorOk && !writeMirrorOk("派发前补写镜像")) return false;

        String script;
        if ("up".equals(kind)) script = LOCKED.equals(a.wakeLockMode) ? TermuxRunner.UP : TermuxRunner.UP_NOLOCK;
        else if ("down".equals(kind)) script = TermuxRunner.DOWN;
        else if ("status".equals(kind)) script = TermuxRunner.STATUS;
        else if ("lock".equals(kind)) script = TermuxRunner.LOCK;
        else if ("unlock".equals(kind)) script = TermuxRunner.UNLOCK;
        else return false;

        String baseId;
        int attempt;
        if ("up".equals(kind) || "down".equals(kind)) {
            if (retry != null && retry.kind.equals(kind)) {
                baseId = retry.baseId;
                attempt = retry.attempt;
            } else {
                if (retry != null) clearRetry();
                baseId = UUID.randomUUID().toString();
                attempt = 1;
            }
        } else {
            baseId = UUID.randomUUID().toString();
            attempt = 1;
        }

        OperationJournal.Entry e = journal.create(kind, baseId, attempt);
        String opId = e.opId;
        OperationJournal.Entry dispatched = journal.markDispatched(opId);
        long now = (dispatched != null && dispatched.dispatchTime > 0)
                ? dispatched.dispatchTime : System.currentTimeMillis();

        boolean sent = TermuxRunner.dispatch(ctx, script, opId, a.generation, reason);
        if (!sent) {
            Logs.add("✗ 发送失败 " + kind + "（" + reason + "）");
            journal.markSuperseded(opId);
            handleOpFailure(kind, attempt, baseId);
            scheduleNextWake();
            reconcile();
            return false;
        }

        Pending p = new Pending();
        p.opId = opId;
        p.kind = kind;
        p.baseId = baseId;
        p.script = script;
        p.attempt = attempt;
        p.dispatchTime = now;
        p.timeoutBase = now;
        p.frozenAt = 0;
        pending = p;

        if ("up".equals(kind)) phase = STARTING;
        else if ("down".equals(kind)) phase = STOPPING;
        else if ("lock".equals(kind) || "unlock".equals(kind)) lastMaintenanceAt = now;

        Logs.add("→ " + kind + " · " + reason + " · attempt " + attempt + " · gen " + a.generation);
        cancelTimeout();
        if (screenOn) armTimeout();
        scheduleNextWake();
        notifyChanged();
        return true;
    }

    private void handleOpFailure(String kind, int attempt, String baseId) {
        if ("up".equals(kind) || "down".equals(kind)) {
            handleUpDownFailure(kind, attempt, baseId, false);
        } else if ("status".equals(kind)) {
            phase = UNKNOWN;
        } else {
            wakeLockSatisfied = false;
            lastMaintenanceAt = System.currentTimeMillis();
        }
    }

    /**
     * up/down 的一次 attempt 失败。
     * keepStarting=true（只对 up 的 12/22）：进程可能还在冷启动，phase 保持 STARTING，
     * 仍按同一退避链推进 attempt，让下次 up 自己去确认。
     */
    private void handleUpDownFailure(String kind, int attempt, String baseId, boolean keepStarting) {
        OperationJournal.Authority a = journal.authority();
        boolean same = "up".equals(kind) ? UP.equals(a.desired) : DOWN.equals(a.desired);
        if (!same) {
            phase = UNKNOWN;
            if (retry != null) clearRetry();
            Logs.add("desired=" + a.desired + "，放弃 " + kind + " 重试");
            return;
        }
        if (attempt >= 4) {
            phase = ERROR;
            lastErrorAt = System.currentTimeMillis();
            clearRetry();
            enterErrorState();
            return;
        }
        phase = (keepStarting && "up".equals(kind)) ? STARTING : UNKNOWN;
        long delay = RETRY_DELAY_MS[attempt - 1];
        long now = System.currentTimeMillis();
        OperationJournal.Retry r = new OperationJournal.Retry();
        r.kind = kind;
        r.baseId = baseId;
        r.attempt = attempt + 1;
        r.failureTime = now;
        r.nextAttemptAt = now + delay;
        journal.saveRetry(r);
        retry = r;
        Logs.add(kind + " 第 " + attempt + " 次未完成 → " + (delay / 1000) + "s 后重试（attempt "
                + (attempt + 1) + "）" + (keepStarting ? " · phase 仍 STARTING" : ""));
    }

    // ---------- ERROR 的独立重试链（v0.20） ----------

    private void clearErrorRetryState() {
        errRetry = null;
        journal.clearErrorRetry();
    }

    /** 进入 ERROR 的同一处把首次重试时间写进 journal，再排闹钟（重建也不丢计划） */
    private void enterErrorState() {
        long now = System.currentTimeMillis();
        OperationJournal.Authority a = journal.authority();
        int count = errRetry != null ? errRetry.count : 0;
        long delay = ERROR_RETRY_DELAY_MS[Math.min(count, ERROR_RETRY_DELAY_MS.length - 1)];
        OperationJournal.ErrorRetry r = new OperationJournal.ErrorRetry();
        r.count = count;
        r.nextAt = now + delay;
        r.generation = a.generation;
        journal.saveErrorRetry(r);
        errRetry = r;
        Logs.add("✗ 重试用完（4 次）→ ERROR；" + (delay / 1000) + "s 后自动重试（ERROR 重试第 "
                + (count + 1) + " 次，desired=" + a.desired + "）");
    }

    /**
     * ERROR 自动重试到点：先校验 desired/phase/generation，再持久化「本次已消费」，然后交给 reconcile 发命令。
     * 每次只试一次（不复用 4 次链）。
     */
    private void maybeRunErrorRetry() {
        if (!ERROR.equals(phase) || errRetry == null) return;
        long now = System.currentTimeMillis();
        if (now < errRetry.nextAt) return;
        OperationJournal.Authority a = journal.authority();
        if (errRetry.generation != a.generation) {
            Logs.add("ERROR 重试计划作废：generation 变了（排程 " + errRetry.generation
                    + " ≠ 当前 " + a.generation + "）");
            clearErrorRetryState();
            phase = UNKNOWN;
            return;
        }
        int used = errRetry.count + 1;
        long delay = ERROR_RETRY_DELAY_MS[Math.min(used, ERROR_RETRY_DELAY_MS.length - 1)];
        OperationJournal.ErrorRetry r = new OperationJournal.ErrorRetry();
        r.count = used;
        r.nextAt = now + delay;
        r.generation = a.generation;
        journal.saveErrorRetry(r);   // 先落盘再发命令：中途被杀也不会重复消费这一次
        errRetry = r;
        phase = UNKNOWN;
        Logs.add("ERROR 自动重试第 " + used + " 次（desired=" + a.desired + "，下次若还失败 "
                + (delay / 1000) + "s 后）");
    }

    // ---------- 超时 ----------

    private void armTimeout() {
        cancelTimeout();
        if (pending == null || !screenOn) return;
        long elapsed = System.currentTimeMillis() - pending.timeoutBase;
        long left = TIMEOUT_MS - elapsed;
        if (left <= 0) {
            h.post(timeoutTask);
        } else {
            h.postDelayed(timeoutTask, left);
        }
    }

    private void cancelTimeout() {
        if (h != null) h.removeCallbacks(timeoutTask);
    }

    private void onPendingTimeout(String reason) {
        Pending p = pending;
        if (p == null) return;
        pending = null;
        cancelTimeout();
        journal.markSuperseded(p.opId);
        Logs.add("✗ " + p.kind + " " + reason + "（attempt " + p.attempt + "）→ SUPERSEDED");
        handleOpFailure(p.kind, p.attempt, p.baseId);
        scheduleNextWake();
        reconcile();
        notifyChanged();
    }

    /** wakeup 闹钟 / 定时器到点：先扫结果，再看 opMaxLife，然后 reconcile */
    public void onWakeupCheck() {
        scanNow("wakeup");
        long now = System.currentTimeMillis();
        if (pending != null) {
            if (now - pending.dispatchTime >= OP_MAX_LIFE_MS) {
                onPendingTimeout("opMaxLife(" + (OP_MAX_LIFE_MS / 1000) + "s) 到了");
                return;
            }
        } else {
            reconcile();
        }
        scheduleNextWake();
    }

    // ---------- 定时器（Handler + AlarmManager wakeup） ----------

    private void scheduleNextWake() {
        long now = System.currentTimeMillis();
        long at = 0;
        if (pending != null) {
            at = pending.dispatchTime + OP_MAX_LIFE_MS;
        }
        if (retry != null && !ERROR.equals(phase)) {
            long t = retry.nextAttemptAt;
            if (t > now && (at == 0 || t < at)) at = t;
        }
        if (ERROR.equals(phase) && errRetry != null) {
            long t = Math.max(errRetry.nextAt, now + 50);
            if (at == 0 || t < at) at = t;
        }
        if (pending == null && needsCompensation()) {
            long t = lastMaintenanceAt + MAINT_MIN_INTERVAL_MS;
            if (t <= now) t = now + (mirrorOk ? 50 : 30000);   // 写不了镜像时别 50ms 空转
            if (at == 0 || t < at) at = t;
        }
        h.removeCallbacks(wakeTick);
        if (at == 0) {
            cancelWakeAlarm();
            return;
        }
        long delay = Math.max(0L, at - now);
        h.postDelayed(wakeTick, delay);
        scheduleWakeAlarm(at);
    }

    private void cancelWakeTimers() {
        h.removeCallbacks(wakeTick);
        cancelWakeAlarm();
    }

    private PendingIntent wakePi() {
        Intent i = new Intent(ctx, WakeReceiver.class);
        i.setAction(WakeReceiver.ACTION_WAKEUP);
        return PendingIntent.getBroadcast(ctx, 3, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private void scheduleWakeAlarm(long at) {
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, wakePi());
        } catch (Throwable t) {
            Logs.add("✗ 排 wakeup 闹钟失败: " + t);
        }
    }

    private void cancelWakeAlarm() {
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am != null) am.cancel(wakePi());
        } catch (Throwable ignore) {
        }
    }

    // ---------- 镜像 / 共享目录自查 ----------

    private boolean writeMirrorOk(String why) {
        mirrorOk = journal.writeMirror();
        if (!mirrorOk) {
            boolean dirOk = ResultScanner.accessible();
            storageChecked = true;
            onStorageBroken("写镜像失败（" + why + "）· 目录自查=" + (dirOk ? "可读写" : "不可读写"));
        } else {
            storageOk = true;
            storageChecked = true;
        }
        return mirrorOk;
    }

    private void onStorageBroken(String msg) {
        storageOk = false;
        storageChecked = true;
        long now = System.currentTimeMillis();
        if (now - lastStorageLogAt > 30000L) {
            lastStorageLogAt = now;
            Logs.add("✗ 结果目录不可用: " + msg + " → 去系统设置开「所有文件访问权限」（重装 APK 会被重置）");
        }
        if (listener != null) listener.onStorageProblem(msg);
        notifyChanged();
    }

    // ---------- 查询 ----------

    public boolean hasPending() {
        return pending != null;
    }

    public String phase() {
        return phase;
    }

    public String describe() {
        OperationJournal.Authority a = journal.authority();
        StringBuilder sb = new StringBuilder();
        sb.append(phase).append(" · 期望 ").append(a.desired).append(" · ").append(a.wakeLockMode)
                .append(" · gen ").append(a.generation);
        if (pending != null) sb.append(" · 在途 ").append(pending.kind);
        if (retry != null && !ERROR.equals(phase)) sb.append(" · 下次 attempt ").append(retry.attempt);
        if (ERROR.equals(phase) && errRetry != null) {
            long left = Math.max(0, (errRetry.nextAt - System.currentTimeMillis()) / 1000L);
            sb.append(" · ERROR ").append(left).append("s 后自动重试");
        }
        return sb.toString();
    }

    private void notifyChanged() {
        if (listener != null) listener.onChanged();
    }
}
