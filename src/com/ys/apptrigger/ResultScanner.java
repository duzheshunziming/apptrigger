package com.ys.apptrigger;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/**
 * 结果读取器：扫 Termux RUN_COMMAND 的 RESULT_DIRECTORY（分文件模式）。
 *
 * 文件（后缀 -<opId>）：err、errmsg、exit_code、stdout、stderr；err 最后写。
 * err=-1 正常（看 exit_code），err=0 取消，其它 Termux 内部错误；
 * err 存在但 exit_code 缺失 → 不得判成功。
 *
 * 这里只负责「读 + 解析 + 删文件」；处理顺序（先 journal/PROCESSED 再删文件）由调用方保证。
 */
public final class ResultScanner {
    /** 共享目录：Termux 写结果文件；apptrigger 读结果 + 写镜像 apptrigger.desired。需要 MANAGE_EXTERNAL_STORAGE */
    public static final String SHARED_DIR = "/storage/emulated/0/Download/ys/ml/pi_result";
    public static final String MIRROR_NAME = "apptrigger.desired";
    /** App 日志文件（Termux 直接读；放在共享存储里，不需要绕界面导出） */
    public static final String LOG_FILE = "/storage/emulated/0/Download/ys/ml/apptrigger.log";

    static final String ERR = "err";
    static final String ERRMSG = "errmsg";
    static final String EXIT_CODE = "exit_code";
    static final String STDOUT = "stdout";
    static final String STDERR = "stderr";

    /** Termux 写 err 的临时文件名格式（在 "err-" 之后）：yyyy-MM-dd_HH.mm.ss.SSS-<suffix> */
    private static final java.util.regex.Pattern ERR_TEMP = java.util.regex.Pattern.compile(
            "^\\d{4}-\\d{2}-\\d{2}_\\d{2}\\.\\d{2}\\.\\d{2}\\.\\d{3}-");

    private static final int MAX_TEXT = 64 * 1024;
    private static final Charset UTF8 = Charset.forName("UTF-8");

    private ResultScanner() {
    }

    public static final class Result {
        public final String opId;
        /** err 文件的值：-1 正常，0 取消，其它 Termux 内部错误；null = 读不到/解析不了 */
        public final Integer err;
        public final String errMsg;
        /** exit_code；null = 缺失（即使 err=-1 也不得判成功） */
        public final Integer exitCode;
        public final String stdout;
        public final String stderr;

        Result(String opId, Integer err, String errMsg, Integer exitCode, String stdout, String stderr) {
            this.opId = opId;
            this.err = err;
            this.errMsg = errMsg == null ? "" : errMsg;
            this.exitCode = exitCode;
            this.stdout = stdout == null ? "" : stdout;
            this.stderr = stderr == null ? "" : stderr;
        }
    }

    private static File file(String prefix, String opId) {
        return new File(SHARED_DIR, prefix + "-" + opId);
    }

    /**
     * 扫共享目录，只返回 err-<opId> 已出现的（err 最后写，所以它出现才算写完整）；
     * 按 err 文件的 mtime 升序（老的在前）。
     * 目录读不了（listFiles 返回 null）也返回空表。
     */
    public static List<Result> scan() {
        List<Result> out = scanRaw();
        return out == null ? new ArrayList<Result>() : out;
    }

    /** 同 scan()，但目录读不了 / listFiles 返回 null 时返回 null（调用方据此做权限自查） */
    public static List<Result> scanRaw() {
        List<Result> out = new ArrayList<>();
        File dir = new File(SHARED_DIR);
        File[] files = dir.listFiles();
        if (files == null) return null;

        List<File> errs = new ArrayList<>();
        for (File f : files) {
            String n = f.getName();
            // 跳过 Termux 的临时文件 err-<yyyy-MM-dd_HH.mm.ss.SSS>-<suffix>：
            // ResultSender 先写它再 rename 成 err<suffix>，扫到会被当成未知 opId，删掉还可能让 rename 失败
            if (n.startsWith("err-") && n.length() > 4 && f.isFile()
                    && !ERR_TEMP.matcher(n.substring(4)).lookingAt()) errs.add(f);
        }
        Collections.sort(errs, new Comparator<File>() {
            public int compare(File a, File b) {
                long x = a.lastModified(), y = b.lastModified();
                return x < y ? -1 : (x > y ? 1 : 0);
            }
        });

        for (File ef : errs) {
            String opId = ef.getName().substring(4);
            Integer err = readInt(ef);
            Integer exitCode = readInt(file(EXIT_CODE, opId));
            String errMsg = readText(file(ERRMSG, opId));
            String stdout = readText(file(STDOUT, opId));
            String stderr = readText(file(STDERR, opId));
            out.add(new Result(opId, err, errMsg, exitCode, stdout, stderr));
        }
        return out;
    }

    /** 删除某个 opId 的全部结果文件（必须在 journal PROCESSED commit 之后调用）；都删掉了返回 true */
    public static boolean deleteFiles(String opId) {
        String[] prefixes = {ERR, ERRMSG, EXIT_CODE, STDOUT, STDERR};
        boolean ok = true;
        for (String p : prefixes) {
            File f = file(p, opId);
            try {
                if (f.exists() && !f.delete() && f.exists()) ok = false;
            } catch (Throwable t) {
                ok = false;
            }
        }
        return ok;
    }

    /** 只读自查（界面刷新用，不建探针文件，不会触发目录事件）：目录在、列得出来、能写 */
    public static boolean dirReadable() {
        try {
            File dir = new File(SHARED_DIR);
            return dir.isDirectory() && dir.listFiles() != null && dir.canWrite();
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 共享目录可读写自查（服务启动、扫描失败时用）。
     * 需要 MANAGE_EXTERNAL_STORAGE；重装 APK 会被重置，失败要提示用户去开。
     */
    public static boolean accessible() {
        try {
            File dir = new File(SHARED_DIR);
            if (!dir.exists() && !dir.mkdirs()) return false;
            if (!dir.isDirectory() || dir.listFiles() == null) return false;
            File probe = new File(dir, ".probe-" + UUID.randomUUID());
            if (!probe.createNewFile()) return false;
            boolean wrote = probe.length() == 0;
            probe.delete();
            return wrote;
        } catch (Throwable t) {
            return false;
        }
    }

    private static Integer readInt(File f) {
        String s = readText(f);
        if (s == null) return null;
        s = s.trim();
        if (s.isEmpty()) return null;
        try {
            return Integer.parseInt(s);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 文件不存在/读不了返回 null；超过 MAX_TEXT 截断（够用，避免意外大文件占内存） */
    private static String readText(File f) {
        if (f == null || !f.isFile()) return null;
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                int room = MAX_TEXT - bos.size();
                if (room <= 0) break;
                bos.write(buf, 0, Math.min(n, room));
            }
            return new String(bos.toByteArray(), UTF8);
        } catch (Throwable t) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignore) {
                }
            }
        }
    }
}
