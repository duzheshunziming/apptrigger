package com.ys.apptrigger;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 操作日志（Operation Journal）+ 权威状态（desired / wakeLockMode / generation）+ 重试链。
 *
 * 全部存在独立 prefs 文件 `state` 里（entries 是 JSON 字符串数组）；
 * 关键顺序处用 commit() 同步落盘（§3.4）。
 * 镜像文件 apptrigger.desired 由 writeMirror() 写（§3.5：prefs commit 之后才写镜像，
 * 镜像写成功才允许发命令）。
 */
public final class OperationJournal {
    public static final String PREFS_STATE = "state";

    static final String K_ENTRIES = "entries";
    static final String K_DESIRED = "desired";
    static final String K_MODE = "wakeLockMode";
    static final String K_GEN = "generation";
    static final String K_RETRY = "retry";
    /** v0.20：ERROR 之后的独立退避链（60/120/240/300 秒单次重试） */
    static final String K_ERROR_RETRY = "errorRetry";

    public static final String CREATED = "CREATED";
    public static final String DISPATCHED = "DISPATCHED";
    public static final String COMPLETED = "COMPLETED";
    public static final String PROCESSED = "PROCESSED";
    public static final String SUPERSEDED = "SUPERSEDED";

    public static final String UP = "UP";
    public static final String DOWN = "DOWN";
    public static final String LOCKED = "LOCKED";
    public static final String UNLOCKED = "UNLOCKED";

    /** PROCESSED / SUPERSEDED 记录的保留时间；未 PROCESSED 的永不因数量被删 */
    public static final long RETENTION_MS = 24L * 3600L * 1000L;
    /** 正常保留目标：总条数超过它才清理过期记录（不是硬上限） */
    public static final int KEEP_TARGET = 50;

    public static final class Entry {
        public String baseId;
        public String opId;
        public String kind;
        public int attempt;
        /** 0 = 还没 DISPATCHED */
        public long dispatchTime;
        public String status;
        public Integer exitCode;
        public long updatedAt;
    }

    public static final class Retry {
        public String kind;
        public String baseId;
        /** 下一次要用的 attempt（从 1 开始） */
        public int attempt;
        public long failureTime;
        public long nextAttemptAt;
    }

    /** v0.20：ERROR 重试链的状态。count = 已经做过的 ERROR 重试次数；generation = 排程时的配置版本 */
    public static final class ErrorRetry {
        public int count;
        public long nextAt;
        public long generation;
    }

    public static final class Authority {
        public String desired;
        public String wakeLockMode;
        public long generation;
    }

    private final SharedPreferences state;
    private final SharedPreferences cfg;

    public OperationJournal(Context ctx) {
        Context app = ctx.getApplicationContext();
        state = app.getSharedPreferences(PREFS_STATE, Context.MODE_PRIVATE);
        cfg = app.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
        ensureAuthority();
    }

    /** 首次运行：desired=DOWN，wakeLockMode 从 grace 设置推导（grace<0 → UNLOCKED），gen=0 */
    private synchronized void ensureAuthority() {
        if (state.contains(K_GEN) && state.contains(K_DESIRED) && state.contains(K_MODE)) return;
        int grace = cfg.getInt("grace", 5);
        state.edit()
                .putString(K_DESIRED, state.getString(K_DESIRED, DOWN))
                .putString(K_MODE, state.getString(K_MODE, grace < 0 ? UNLOCKED : LOCKED))
                .putLong(K_GEN, state.getLong(K_GEN, 0))
                .commit();
    }

    // ---------- 权威期望配置（desired / wakeLockMode / generation） ----------

    public synchronized Authority authority() {
        Authority a = new Authority();
        a.desired = state.getString(K_DESIRED, DOWN);
        a.wakeLockMode = state.getString(K_MODE, LOCKED);
        a.generation = state.getLong(K_GEN, 0);
        return a;
    }

    /**
     * 更新期望配置：desired 或 wakeLockMode 任一变化 → generation + 1，commit 同步落盘。
     * 不写镜像——调用方在 commit 之后调用 writeMirror()（§3.5 顺序）。
     */
    public synchronized Authority updateAuthority(String desired, String wakeLockMode) {
        Authority cur = authority();
        boolean changed = !cur.desired.equals(desired) || !cur.wakeLockMode.equals(wakeLockMode);
        long gen = changed ? cur.generation + 1 : cur.generation;
        state.edit()
                .putString(K_DESIRED, desired)
                .putString(K_MODE, wakeLockMode)
                .putLong(K_GEN, gen)
                .commit();
        Authority a = new Authority();
        a.desired = desired;
        a.wakeLockMode = wakeLockMode;
        a.generation = gen;
        return a;
    }

    /**
     * 把权威状态原子写到共享目录的 apptrigger.desired（三行纯文本，UTF-8、LF，tmp→rename）。
     * 写失败返回 false —— 调用方不得发命令。
     */
    public boolean writeMirror() {
        Authority a = authority();
        String text = "gen=" + a.generation
                + "\ndesired=" + a.desired
                + "\nwakeLockMode=" + a.wakeLockMode + "\n";
        return writeMirrorText(text);
    }

    public static boolean writeMirrorText(String text) {
        File tmp = null;
        try {
            File dir = new File(ResultScanner.SHARED_DIR);
            if (!dir.exists() && !dir.mkdirs()) return false;
            tmp = new File(dir, ResultScanner.MIRROR_NAME + ".tmp");
            File dst = new File(dir, ResultScanner.MIRROR_NAME);
            FileOutputStream fos = new FileOutputStream(tmp);
            try {
                fos.write(text.getBytes("UTF-8"));
                fos.flush();
                try {
                    fos.getFD().sync();
                } catch (Throwable ignore) {
                }
            } finally {
                fos.close();
            }
            if (tmp.renameTo(dst)) return true;
            // 有的 FUSE 上目标已存在时 renameTo 会失败：删旧再改名（中间极短空窗，脚本会 fail-closed exit 23）
            if (dst.exists() && dst.delete() && tmp.renameTo(dst)) return true;
            tmp.delete();
            return false;
        } catch (Throwable t) {
            if (tmp != null) {
                try {
                    tmp.delete();
                } catch (Throwable ignore) {
                }
            }
            return false;
        }
    }

    // ---------- journal entries ----------

    public synchronized List<Entry> entries() {
        return loadEntries();
    }

    public synchronized Entry findByOpId(String opId) {
        if (opId == null) return null;
        for (Entry e : loadEntries()) {
            if (opId.equals(e.opId)) return e;
        }
        return null;
    }

    /** 还没 PROCESSED 的记录（重建恢复用） */
    public synchronized List<Entry> unfinished() {
        List<Entry> out = new ArrayList<>();
        for (Entry e : loadEntries()) {
            if (!PROCESSED.equals(e.status)) out.add(e);
        }
        return out;
    }

    /**
     * 创建一条 CREATED 记录并 commit。baseId 传 null 会生成新的 UUID；
     * opId = "<kind>-<baseId>-a<attempt>"。
     */
    public synchronized Entry create(String kind, String baseId, int attempt) {
        if (baseId == null || baseId.isEmpty()) baseId = UUID.randomUUID().toString();
        if (attempt < 1) attempt = 1;
        Entry e = new Entry();
        e.baseId = baseId;
        e.opId = kind + "-" + baseId + "-a" + attempt;
        e.kind = kind;
        e.attempt = attempt;
        e.dispatchTime = 0;
        e.status = CREATED;
        e.updatedAt = System.currentTimeMillis();
        List<Entry> list = loadEntries();
        // 崩溃恢复后可能用同一个 baseId+attempt 重试（opId 相同）：旧那条换掉，不留重复
        for (int i = list.size() - 1; i >= 0; i--) {
            if (e.opId.equals(list.get(i).opId)) list.remove(i);
        }
        list.add(e);
        save(list);
        return e;
    }

    /** 发 RUN_COMMAND 之前调：DISPATCHED + 记 dispatchTime，commit */
    public synchronized Entry markDispatched(String opId) {
        List<Entry> list = loadEntries();
        Entry e = findIn(list, opId);
        if (e == null) return null;
        long now = System.currentTimeMillis();
        if (e.dispatchTime == 0) e.dispatchTime = now;
        e.status = DISPATCHED;
        e.updatedAt = now;
        save(list);
        return e;
    }

    /** 收到回执：COMPLETED（+ exitCode，可为 null），commit */
    public synchronized Entry markCompleted(String opId, Integer exitCode) {
        List<Entry> list = loadEntries();
        Entry e = findIn(list, opId);
        if (e == null) return null;
        e.status = COMPLETED;
        e.exitCode = exitCode;
        e.updatedAt = System.currentTimeMillis();
        save(list);
        return e;
    }

    /** 状态机处理完：PROCESSED，commit；之后调用方才删结果文件 */
    public synchronized Entry markProcessed(String opId) {
        List<Entry> list = loadEntries();
        Entry e = findIn(list, opId);
        if (e == null) return null;
        e.status = PROCESSED;
        e.updatedAt = System.currentTimeMillis();
        save(list);
        return e;
    }

    /** 超时/被替换：SUPERSEDED，commit（迟到回执照常查得到这条记录） */
    public synchronized Entry markSuperseded(String opId) {
        List<Entry> list = loadEntries();
        Entry e = findIn(list, opId);
        if (e == null) return null;
        e.status = SUPERSEDED;
        e.updatedAt = System.currentTimeMillis();
        save(list);
        return e;
    }

    private static Entry findIn(List<Entry> list, String opId) {
        if (opId == null) return null;
        for (Entry e : list) {
            if (opId.equals(e.opId)) return e;
        }
        return null;
    }

    // ---------- 重试链 ----------

    public synchronized Retry retry() {
        String s = state.getString(K_RETRY, null);
        if (s == null || s.isEmpty()) return null;
        try {
            JSONObject o = new JSONObject(s);
            Retry r = new Retry();
            r.kind = o.optString("kind", "");
            r.baseId = o.optString("baseId", "");
            r.attempt = o.optInt("attempt", 1);
            r.failureTime = o.optLong("failureTime", 0);
            r.nextAttemptAt = o.optLong("nextAttemptAt", 0);
            if (r.kind.isEmpty() || r.baseId.isEmpty()) return null;
            return r;
        } catch (Throwable t) {
            return null;
        }
    }

    public synchronized void saveRetry(Retry r) {
        if (r == null) {
            clearRetry();
            return;
        }
        try {
            JSONObject o = new JSONObject();
            o.put("kind", r.kind);
            o.put("baseId", r.baseId);
            o.put("attempt", r.attempt);
            o.put("failureTime", r.failureTime);
            o.put("nextAttemptAt", r.nextAttemptAt);
            state.edit().putString(K_RETRY, o.toString()).commit();
        } catch (Throwable ignore) {
        }
    }

    public synchronized void clearRetry() {
        state.edit().remove(K_RETRY).commit();
    }

    // ---------- ERROR 重试链（v0.20） ----------

    public synchronized ErrorRetry errorRetry() {
        String s = state.getString(K_ERROR_RETRY, null);
        if (s == null || s.isEmpty()) return null;
        try {
            JSONObject o = new JSONObject(s);
            ErrorRetry r = new ErrorRetry();
            r.count = o.optInt("count", 0);
            r.nextAt = o.optLong("nextAt", 0);
            r.generation = o.optLong("generation", -1);
            if (r.nextAt <= 0) return null;
            return r;
        } catch (Throwable t) {
            return null;
        }
    }

    public synchronized void saveErrorRetry(ErrorRetry r) {
        if (r == null) {
            clearErrorRetry();
            return;
        }
        try {
            JSONObject o = new JSONObject();
            o.put("count", r.count);
            o.put("nextAt", r.nextAt);
            o.put("generation", r.generation);
            state.edit().putString(K_ERROR_RETRY, o.toString()).commit();
        } catch (Throwable ignore) {
        }
    }

    public synchronized void clearErrorRetry() {
        state.edit().remove(K_ERROR_RETRY).commit();
    }

    // ---------- 读写 + 清理 ----------

    private List<Entry> loadEntries() {
        List<Entry> out = new ArrayList<>();
        String s = state.getString(K_ENTRIES, "[]");
        try {
            JSONArray arr = new JSONArray(s);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                Entry e = new Entry();
                e.baseId = o.optString("baseId", "");
                e.opId = o.optString("opId", "");
                e.kind = o.optString("kind", "");
                e.attempt = o.optInt("attempt", 1);
                e.dispatchTime = o.optLong("dispatchTime", 0);
                e.status = o.optString("status", CREATED);
                if (o.has("exitCode") && !o.isNull("exitCode")) e.exitCode = o.optInt("exitCode");
                e.updatedAt = o.optLong("updatedAt", 0);
                if (!e.opId.isEmpty()) out.add(e);
            }
        } catch (Throwable ignore) {
            // 损坏的 JSON 当作空表，不崩溃；调用方看到日志缺失可以自己发现
        }
        return out;
    }

    /** 清理 + 同步落盘（commit） */
    private void save(List<Entry> list) {
        // 总数超过正常保留目标时，才清掉 24h 前的 PROCESSED / SUPERSEDED；未完成记录永不删
        if (list.size() > KEEP_TARGET) {
            long cutoff = System.currentTimeMillis() - RETENTION_MS;
            for (int i = list.size() - 1; i >= 0 && list.size() > KEEP_TARGET; i--) {
                Entry e = list.get(i);
                boolean finished = PROCESSED.equals(e.status) || SUPERSEDED.equals(e.status);
                if (finished && e.updatedAt < cutoff) list.remove(i);
            }
        }
        JSONArray arr = new JSONArray();
        try {
            for (Entry e : list) {
                JSONObject o = new JSONObject();
                o.put("baseId", e.baseId);
                o.put("opId", e.opId);
                o.put("kind", e.kind);
                o.put("attempt", e.attempt);
                o.put("dispatchTime", e.dispatchTime);
                o.put("status", e.status);
                if (e.exitCode != null) o.put("exitCode", e.exitCode.intValue());
                o.put("updatedAt", e.updatedAt);
                arr.put(o);
            }
        } catch (Throwable ignore) {
        }
        state.edit().putString(K_ENTRIES, arr.toString()).commit();
    }
}
