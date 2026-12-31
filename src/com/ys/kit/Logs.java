package com.ys.kit;

import java.io.File;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;

/**
 * 进程内环形日志 + 可选的文件落盘（给 Termux 直接读，不靠界面截图/导出）。
 *
 * 格式固定 "MM-dd HH:mm:ss  <内容>"，新的在上。
 * 文件模式：每条 add() 都 append 到指定文件（UTF-8，一行一条）；打开时若已超 512KB，
 * 旧文件改名 .old 留一份，再从头写。
 */
public final class Logs {
    private static int max = 500;
    private static final ArrayList<String> LINES = new ArrayList<>();
    private static final SimpleDateFormat FMT = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US);
    private static final int FILE_MAX = 512 * 1024;
    private static File file;

    private Logs() {
    }

    /** 设了以后每条日志都会 append 到 f（传 null 关掉文件模式）。失败静默，不影响内存日志 */
    public static synchronized void setFile(File f) {
        file = f;
        if (f == null) return;
        try {
            File p = f.getParentFile();
            if (p != null && !p.exists()) p.mkdirs();
            if (f.exists() && f.length() > FILE_MAX) {
                File old = new File(f.getPath() + ".old");
                if (old.exists()) old.delete();
                f.renameTo(old);
            }
        } catch (Throwable ignore) {
        }
    }

    /** 某屏日志特别多的时候调一下容量 */
    public static synchronized void setMax(int n) {
        max = n > 0 ? n : 1;
        while (LINES.size() > max) LINES.remove(0);
    }

    public static synchronized void add(String s) {
        String line = FMT.format(new Date()) + "  " + s;
        LINES.add(line);
        while (LINES.size() > max) LINES.remove(0);
        File f = file;
        if (f != null) {
            FileOutputStream out = null;
            try {
                out = new FileOutputStream(f, true);
                out.write((line + "\n").getBytes("UTF-8"));
            } catch (Throwable ignore) {
            } finally {
                if (out != null) {
                    try {
                        out.close();
                    } catch (Throwable ignore) {
                    }
                }
            }
        }
    }

    public static synchronized String dump() {
        StringBuilder sb = new StringBuilder();
        for (int i = LINES.size() - 1; i >= 0; i--) {   // 新的在上
            sb.append(LINES.get(i)).append('\n');
        }
        return sb.length() == 0 ? "（暂无日志）" : sb.toString();
    }

    public static synchronized int size() {
        return LINES.size();
    }

    public static synchronized void clear() {
        LINES.clear();
    }
}
