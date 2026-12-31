package com.ys.apptrigger;

import com.ys.kit.Logs;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;

/**
 * 拼 RUN_COMMAND intent 交给 Termux 的 RunCommandService。
 *
 * v0.16（DESIGN §5.1）：ARGUMENTS=[opId, generation]；结果走 RESULT_DIRECTORY 分文件回执
 * （后缀 -<opId>；err 最后写），不挂 PendingIntent。
 */
public final class TermuxRunner {
    public static final String TERMUX_PKG = "com.termux";
    public static final String SVC = "com.termux.app.RunCommandService";
    public static final String ACTION = "com.termux.RUN_COMMAND";
    public static final String PERM = "com.termux.permission.RUN_COMMAND";

    public static final String HOME = "/data/data/com.termux/files/home";
    public static final String UP = HOME + "/ml/mcps-up.sh";
    /** 宽限 = -1（只拉不停）时用这个：不拿唤醒锁 */
    public static final String UP_NOLOCK = HOME + "/ml/mcps-up-nolock.sh";
    public static final String DOWN = HOME + "/ml/mcps-down.sh";
    public static final String STATUS = HOME + "/ml/mcps-status.sh";
    public static final String LOCK = HOME + "/ml/mcps-lock.sh";
    public static final String UNLOCK = HOME + "/ml/mcps-unlock.sh";

    /** 结果目录（= 镜像 apptrigger.desired 所在目录；和 ResultScanner.SHARED_DIR 一致） */
    public static final String RESULT_DIR = ResultScanner.SHARED_DIR;

    private static final String EX_PATH = "com.termux.RUN_COMMAND_PATH";
    private static final String EX_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR";
    private static final String EX_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND";
    private static final String EX_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS";
    private static final String EX_RESULT_DIRECTORY = "com.termux.RUN_COMMAND_RESULT_DIRECTORY";
    private static final String EX_RESULT_SINGLE_FILE = "com.termux.RUN_COMMAND_RESULT_SINGLE_FILE";
    private static final String EX_RESULT_FILES_SUFFIX = "com.termux.RUN_COMMAND_RESULT_FILES_SUFFIX";

    private TermuxRunner() {
    }

    public static boolean hasPerm(Context c) {
        try {
            return c.checkSelfPermission(PERM) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean installed(Context c) {
        try {
            c.getPackageManager().getPackageInfo(TERMUX_PKG, 0);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * v0.16 发送入口。
     *
     * @param opId      本次 attempt 的 opId（结果文件名后缀 -opId）
     * @param generation 期望配置版本号（脚本拿它和镜像比对，不匹配 exit 4 STALE）
     * @param why       谁让它跑的（只写进 App 日志，方便对人）
     * @return true = startService 没抛异常（L1 REQUEST_ACCEPTED，不算成功依据）
     */
    public static boolean dispatch(Context ctx, String script, String opId, long generation, String why) {
        String name = script.substring(script.lastIndexOf('/') + 1);
        if (!installed(ctx)) {
            Logs.add("✗ 没装 Termux");
            return false;
        }
        if (!hasPerm(ctx)) {
            Logs.add("✗ 缺 RUN_COMMAND 权限 → pm grant " + ctx.getPackageName() + " " + PERM);
            return false;
        }
        Intent i = new Intent();
        i.setPackage(TERMUX_PKG);
        i.setClassName(TERMUX_PKG, SVC);
        i.setAction(ACTION);
        i.putExtra(EX_PATH, script);
        i.putExtra(EX_WORKDIR, HOME);
        i.putExtra(EX_BACKGROUND, true);
        i.putExtra(EX_ARGUMENTS, new String[]{opId, String.valueOf(generation)});
        i.putExtra(EX_RESULT_DIRECTORY, RESULT_DIR);
        i.putExtra(EX_RESULT_SINGLE_FILE, false);
        i.putExtra(EX_RESULT_FILES_SUFFIX, "-" + opId);
        try {
            ctx.startService(i);
            Logs.add("→ 已发送 " + name + " op=" + opId + " gen=" + generation + "（" + why + "）");
            return true;
        } catch (Throwable t) {
            Logs.add("✗ startService 失败: " + t);
            return false;
        }
    }

}
