package com.ys.apptrigger;

import com.ys.kit.Logs;
import com.ys.kit.Ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.AppOpsManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ResolveInfo;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.method.ScrollingMovementMethod;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

public class MainActivity extends Activity {
    static final String PREFS = "cfg";
    static final String DEF_TARGET = "me.rerere.rikkahub";

    private SharedPreferences sp;
    private TextView vTarget, vPerm, vUsage, vStorage, vService, vChannel, vWatcher, vSwitches;
    private TextView logView, subTitle;
    private CheckBox enableBox, watchdogBox, pollBox, idleScanBox;
    private EditText graceEdit;

    private final Handler h = new Handler(Looper.getMainLooper());
    private final Runnable refresh = new Runnable() {
        public void run() {
            refreshUi();
            h.postDelayed(this, 1500);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Logs.setFile(new java.io.File(ResultScanner.LOG_FILE));
        sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (!sp.contains("target")) {
            sp.edit().putString("target", DEF_TARGET).apply();
        }
        if (!sp.contains("grace")) {
            sp.edit().putInt("grace", 5).apply();
        }
        setContentView(buildUi());
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 7);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        h.post(refresh);
    }

    @Override
    protected void onPause() {
        h.removeCallbacks(refresh);
        super.onPause();
    }

    // ---------- 小工具 ----------

    private int dp(int v) {
        return Ui.dp(this, v);
    }

    private String versionName() {
        try {
            String v = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            return v == null ? "?" : v;
        } catch (Throwable t) {
            return "?";
        }
    }

    private LinearLayout card() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(dp(16), dp(14), dp(16), dp(14));
        l.setBackground(Ui.round(this, Ui.CARD, 18));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(12);
        l.setLayoutParams(lp);
        return l;
    }

    private TextView sectionTitle(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(Ui.DIM);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        t.setLetterSpacing(0.08f);
        t.setPadding(0, 0, 0, dp(8));
        return t;
    }

    /** 卡片里的一行「标签 —— 值」，返回右边的值，好让 refreshUi 改 */
    private TextView row(LinearLayout parent, String label) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setPadding(0, dp(5), 0, dp(5));
        TextView k = new TextView(this);
        k.setText(label);
        k.setTextColor(Ui.DIM);
        k.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        r.addView(k, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView v = new TextView(this);
        v.setText("—");
        v.setTextColor(Ui.TEXT);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        v.setGravity(Gravity.END);
        r.addView(v, new LinearLayout.LayoutParams(-2, -2));
        parent.addView(r);
        return v;
    }

    private Button button(String text, boolean primary, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setTextColor(primary ? Ui.BG : Ui.TEXT);
        b.setBackground(Ui.round(this, primary ? Ui.ACCENT : Ui.CARD2, 14));
        b.setPadding(dp(12), dp(10), dp(12), dp(10));
        b.setMinHeight(dp(44));
        b.setStateListAnimator(null);
        b.setOnClickListener(l);
        return b;
    }

    private LinearLayout hrow() {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setPadding(0, dp(4), 0, dp(4));
        return r;
    }

    private LinearLayout.LayoutParams cell(boolean withGap) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);
        if (withGap) lp.leftMargin = dp(8);
        return lp;
    }

    private CheckBox check(String text, boolean checked) {
        CheckBox c = new CheckBox(this);
        c.setText(text);
        c.setTextColor(Ui.TEXT);
        c.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        c.setChecked(checked);
        c.setButtonTintList(new ColorStateList(
                new int[][]{{android.R.attr.state_checked}, {}},
                new int[]{Ui.ACCENT, Ui.DIM}));
        c.setPadding(0, dp(7), 0, dp(7));
        return c;
    }

    // ---------- 界面 ----------

    private View buildUi() {
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(Ui.BG);
        sv.setClipToPadding(false);
        // targetSdk 35 起内容被强制画到状态栏底下，自己按系统栏高度让位
        sv.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                android.graphics.Insets b = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                v.setPadding(0, b.top, 0, b.bottom);
                return insets;
            }
        });

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(18), dp(18), dp(28));
        sv.addView(root, new LinearLayout.LayoutParams(-1, -2));

        // ---- 头部 ----
        TextView title = new TextView(this);
        title.setText("应用跟随");
        title.setTextColor(Ui.TEXT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        subTitle = new TextView(this);
        subTitle.setText("Termux MCP · v" + versionName());
        subTitle.setTextColor(Ui.DIM);
        subTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        subTitle.setPadding(0, dp(5), 0, dp(2));
        root.addView(subTitle);

        // ---- 状态 ----
        LinearLayout st = card();
        st.addView(sectionTitle("现在"));
        vTarget = row(st, "目标 App");
        vPerm = row(st, "RUN_COMMAND 权限");
        vUsage = row(st, "使用情况访问");
        vStorage = row(st, "结果目录权限");
        vService = row(st, "跟随 / 服务");
        vChannel = row(st, "Shizuku 通道");
        vWatcher = row(st, "目录监听");
        vSwitches = row(st, "看门狗 / 轮询兜底");
        root.addView(st);

        // ---- 目标与宽限 ----
        LinearLayout tg = card();
        tg.addView(sectionTitle("目标与宽限"));
        LinearLayout t1 = hrow();
        t1.addView(button("选目标 App", true, new View.OnClickListener() {
            public void onClick(View v) {
                pickTarget();
            }
        }), cell(false));
        t1.addView(button("手动填包名", false, new View.OnClickListener() {
            public void onClick(View v) {
                manualTarget();
            }
        }), cell(true));
        tg.addView(t1);

        LinearLayout t2 = hrow();
        TextView gl = new TextView(this);
        gl.setText("宽限");
        gl.setTextColor(Ui.DIM);
        gl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        t2.addView(gl, new LinearLayout.LayoutParams(0, -2, 1f));

        graceEdit = new EditText(this);
        graceEdit.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED);
        graceEdit.setText(String.valueOf(sp.getInt("grace", 5)));
        graceEdit.setTextColor(Ui.TEXT);
        graceEdit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        graceEdit.setBackground(Ui.round(this, Ui.CARD2, 12));
        graceEdit.setPadding(dp(12), dp(8), dp(12), dp(8));
        graceEdit.setEms(3);
        graceEdit.setGravity(Gravity.CENTER);
        t2.addView(graceEdit, new LinearLayout.LayoutParams(-2, -2));

        TextView gu = new TextView(this);
        gu.setText(" 分钟");
        gu.setTextColor(Ui.DIM);
        gu.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        t2.addView(gu);

        Button save = button("存", false, new View.OnClickListener() {
            public void onClick(View v) {
                try {
                    int n = Integer.parseInt(graceEdit.getText().toString().trim());
                    sp.edit().putInt("grace", n).apply();
                    Logs.add("宽限改成 " + (n < 0 ? "只拉不停" : n + " 分钟"));
                    WatchService svc = WatchService.inst;
                    if (svc != null) svc.onSettingsChanged();
                    toast(n < 0 ? "只拉起，不收回" : ("宽限 " + n + " 分钟"));
                    refreshUi();
                } catch (Throwable t) {
                    toast("数字不对");
                }
            }
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-2, -2);
        slp.leftMargin = dp(8);
        t2.addView(save, slp);
        tg.addView(t2);

        TextView hint = new TextView(this);
        hint.setText("填 -1 就是只拉起、永不收回（这时不拿 Termux 的唤醒锁）");
        hint.setTextColor(Ui.DIM);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        hint.setPadding(0, dp(8), 0, 0);
        tg.addView(hint);
        root.addView(tg);

        // ---- 开关 ----
        LinearLayout sw = card();
        sw.addView(sectionTitle("开关"));

        enableBox = check("启用跟随（常驻前台服务）", sp.getBoolean("enabled", false));
        enableBox.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                boolean on = enableBox.isChecked();
                sp.edit().putBoolean("enabled", on).apply();
                try {
                    if (on) {
                        WatchService.start(MainActivity.this);
                        WatchdogJobService.ensure(MainActivity.this);
                        Logs.add("启用跟随：起服务 + 排看门狗");
                        toast("已启动");
                    } else {
                        WatchService.stop(MainActivity.this);
                        WatchdogJobService.cancel(MainActivity.this);
                        Logs.add("关掉跟随：停服务");
                        toast("已停");
                    }
                } catch (Throwable t) {
                    toast("启停失败：" + t);
                    Logs.add("✗ 启停失败: " + t);
                }
                refreshUi();
            }
        });
        sw.addView(enableBox);

        watchdogBox = check("看门狗：被系统杀掉后自动拉回来", sp.getBoolean("watchdog", true));
        watchdogBox.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                boolean on = watchdogBox.isChecked();
                sp.edit().putBoolean("watchdog", on).apply();
                if (on) {
                    WatchdogJobService.ensure(MainActivity.this);
                    Logs.add("看门狗已开（15 分钟一次）");
                    toast("看门狗已开");
                } else {
                    WatchdogJobService.cancel(MainActivity.this);
                    Logs.add("看门狗已关");
                    toast("看门狗已关");
                }
                refreshUi();
            }
        });
        sw.addView(watchdogBox);

        pollBox = check("Shizuku 不可用时自动轮询", sp.getBoolean("pollfallback", true));
        pollBox.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                boolean on = pollBox.isChecked();
                sp.edit().putBoolean("pollfallback", on).apply();
                WatchService s = WatchService.inst;
                if (s != null) s.onPollFallbackChanged();
                Logs.add(on ? "轮询兜底已开" : "轮询兜底已关（只认事件通道）");
                toast(on ? "轮询兜底已开" : "轮询兜底已关");
                refreshUi();
            }
        });
        sw.addView(pollBox);

        idleScanBox = check("空闲时每 30 秒兜底扫一次结果目录", sp.getBoolean("idlescan", true));
        idleScanBox.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                boolean on = idleScanBox.isChecked();
                sp.edit().putBoolean("idlescan", on).apply();
                WatchService s = WatchService.inst;
                if (s != null) s.onScanSwitchChanged();
                Logs.add(on ? "空闲兜底扫描已开（30s）" : "空闲兜底扫描已关（只靠目录事件）");
                toast(on ? "空闲兜底扫描已开" : "空闲兜底扫描已关");
                refreshUi();
            }
        });
        sw.addView(idleScanBox);
        root.addView(sw);

        // ---- 操作 ----
        LinearLayout op = card();
        op.addView(sectionTitle("手动做点什么"));
        LinearLayout o1 = hrow();
        o1.addView(button("测一次 up", false, new View.OnClickListener() {
            public void onClick(View v) {
                WatchService s = WatchService.inst;
                if (s == null) { toast("服务没在跑"); return; }
                s.manualDesired("UP", "界面手动测试 up");
                refreshUi();
            }
        }), cell(false));
        o1.addView(button("测一次 down", false, new View.OnClickListener() {
            public void onClick(View v) {
                WatchService s = WatchService.inst;
                if (s == null) { toast("服务没在跑"); return; }
                s.manualDesired("DOWN", "界面手动测试 down");
                refreshUi();
            }
        }), cell(true));
        op.addView(o1);

        LinearLayout o2 = hrow();
        o2.addView(button("打开目标 App", false, new View.OnClickListener() {
            public void onClick(View v) {
                String pkg = sp.getString("target", "");
                if (pkg.isEmpty()) {
                    toast("先选目标 App");
                    return;
                }
                Intent i = getPackageManager().getLaunchIntentForPackage(pkg);
                if (i == null) {
                    toast("找不着启动入口：" + pkg);
                    return;
                }
                startActivity(i);
            }
        }), cell(false));
        o2.addView(button("连 Shizuku 通道", false, new View.OnClickListener() {
            public void onClick(View v) {
                shizukuSetup();
            }
        }), cell(true));
        op.addView(o2);

        op.addView(button("使用情况访问权限（跳系统设置）", false, new View.OnClickListener() {
            public void onClick(View v) {
                try {
                    startActivity(new Intent(android.provider.Settings.ACTION_USAGE_ACCESS_SETTINGS));
                } catch (Throwable t) {
                    toast("打不开：" + t);
                }
            }
        }));
        op.addView(button("所有文件访问权限（跳系统设置）", false, new View.OnClickListener() {
            public void onClick(View v) {
                try {
                    Intent i = new Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                    i.setData(android.net.Uri.parse("package:" + getPackageName()));
                    startActivity(i);
                } catch (Throwable t) {
                    try {
                        startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                    } catch (Throwable t2) {
                        toast("打不开：" + t2);
                    }
                }
            }
        }));
        root.addView(op);

        // ---- 日志 ----
        LinearLayout lg = card();
        lg.addView(sectionTitle("日志（新的在上）"));

        logView = new TextView(this);
        logView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextColor(Ui.TEXT);
        logView.setTextIsSelectable(true);
        logView.setLineSpacing(dp(3), 1f);
        logView.setMinLines(10);
        logView.setMovementMethod(new ScrollingMovementMethod());
        lg.addView(logView);

        LinearLayout lb = hrow();
        lb.setPadding(0, dp(8), 0, 0);
        lb.addView(button("复制日志", false, new View.OnClickListener() {
            public void onClick(View v) {
                try {
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    cm.setPrimaryClip(ClipData.newPlainText("apptrigger 日志", Logs.dump()));
                    toast("已复制 " + Logs.size() + " 行");
                } catch (Throwable t) {
                    toast("复制失败：" + t);
                }
            }
        }), cell(false));
        lb.addView(button("清空", false, new View.OnClickListener() {
            public void onClick(View v) {
                Logs.clear();
                refreshUi();
            }
        }), cell(true));
        lg.addView(lb);
        root.addView(lg);

        return sv;
    }

    private void refreshUi() {
        String target = sp.getString("target", "");
        boolean hasTarget = !target.isEmpty();
        vTarget.setText(hasTarget ? target : "未选");
        vTarget.setTextColor(hasTarget ? Ui.TEXT : Ui.BAD);

        boolean perm = TermuxRunner.hasPerm(this);
        vPerm.setText(perm ? "已授予" : "没授予");
        vPerm.setTextColor(perm ? Ui.OK : Ui.BAD);

        boolean usage = usageGranted();
        vUsage.setText(usage ? "已开" : "未开");
        vUsage.setTextColor(usage ? Ui.OK : Ui.BAD);

        boolean stOk;
        if (CommandCoordinator.storageChecked) {
            stOk = CommandCoordinator.storageOk;
        } else {
            stOk = ResultScanner.dirReadable();
        }
        vStorage.setText(stOk ? "可读写" : "不可读写（去开所有文件访问权限）");
        vStorage.setTextColor(stOk ? Ui.OK : Ui.BAD);

        boolean en = sp.getBoolean("enabled", false);
        vService.setText((en ? "跟随开" : "跟随关") + " · " + (WatchService.alive ? "服务在跑" : "服务没跑"));
        vService.setTextColor(!en ? Ui.DIM : (WatchService.alive ? Ui.OK : Ui.BAD));

        vChannel.setText(ShizukuFg.status);
        vChannel.setTextColor(ShizukuFg.connected ? Ui.OK : Ui.BAD);

        int wst = WatchService.watcherState();
        vWatcher.setText(wst == ResultWatcher.STATE_ON ? "开"
                : (wst == ResultWatcher.STATE_RESTARTING ? "重启中" : "关"));
        vWatcher.setTextColor(wst == ResultWatcher.STATE_ON ? Ui.OK
                : (wst == ResultWatcher.STATE_RESTARTING ? Ui.DIM : Ui.BAD));

        vSwitches.setText("看门狗 " + (sp.getBoolean("watchdog", true) ? "开" : "关")
                + " · 轮询 " + (sp.getBoolean("pollfallback", true) ? "开" : "关")
                + " · 空闲扫 " + (sp.getBoolean("idlescan", true) ? "开" : "关"));
        vSwitches.setTextColor(Ui.DIM);

        if (logView != null) logView.setText(coloredLogs());
    }

    /** 日志按内容上点颜色：✗ 红、拉起/发送 蓝、宽限/切换 灰 */
    private CharSequence coloredLogs() {
        String all = Logs.dump();
        SpannableString ss = new SpannableString(all);
        int pos = 0;
        for (String ln : all.split("\n", -1)) {
            int c = Ui.TEXT;
            if (ln.startsWith("✗")) c = Ui.BAD;
            else if (ln.contains("拉起") || ln.contains("已发送")) c = Ui.ACCENT;
            else if (ln.contains("宽限") || ln.contains("前台") || ln.contains("熄屏") || ln.contains("亮屏")) c = Ui.DIM;
            int end = Math.min(ss.length(), pos + ln.length());
            if (end > pos) ss.setSpan(new ForegroundColorSpan(c), pos, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            pos = end + 1;
        }
        return ss;
    }

    private final rikka.shizuku.Shizuku.OnRequestPermissionResultListener permListener =
            new rikka.shizuku.Shizuku.OnRequestPermissionResultListener() {
                public void onRequestPermissionResult(int requestCode, int grantResult) {
                    if (grantResult == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                        Logs.add("Shizuku 权限已授予");
                        ShizukuFg.start(MainActivity.this);
                    } else {
                        Logs.add("Shizuku 权限被拒绝");
                    }
                    refreshUi();
                }
            };

    private void shizukuSetup() {
        try {
            if (!rikka.shizuku.Shizuku.pingBinder()) {
                toast("Shizuku 没在跑，先把 Shizuku 启动起来");
                Logs.add("Shizuku 没在跑，连不上通道");
                return;
            }
            if (rikka.shizuku.Shizuku.checkSelfPermission()
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                rikka.shizuku.Shizuku.addRequestPermissionResultListener(permListener);
                rikka.shizuku.Shizuku.requestPermission(1001);
                toast("去 Shizuku 的弹窗里点「允许」");
                Logs.add("向 Shizuku 申请权限");
                return;
            }
            Logs.add("手动连接 Shizuku 事件通道");
            ShizukuFg.start(this);
            toast("正在连接事件通道");
        } catch (Throwable t) {
            toast("Shizuku 调用失败：" + t);
            Logs.add("✗ Shizuku 调用失败: " + t);
        }
    }

    private boolean usageGranted() {
        try {
            AppOpsManager a = (AppOpsManager) getSystemService(Context.APP_OPS_SERVICE);
            if (a == null) return false;
            int mode = a.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), getPackageName());
            return mode == AppOpsManager.MODE_ALLOWED;
        } catch (Throwable t) {
            return false;
        }
    }

    private void pickTarget() {
        Intent main = new Intent(Intent.ACTION_MAIN, null);
        main.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> list = getPackageManager().queryIntentActivities(main, 0);
        final ArrayList<String[]> pairs = new ArrayList<>();   // {label, pkg}
        for (ResolveInfo ri : list) {
            if (ri.activityInfo == null) continue;
            String pkg = ri.activityInfo.packageName;
            if (pkg.equals(getPackageName())) continue;
            boolean dup = false;
            for (String[] q : pairs) if (q[1].equals(pkg)) { dup = true; break; }
            if (dup) continue;
            CharSequence lab = ri.loadLabel(getPackageManager());
            pairs.add(new String[]{lab == null ? pkg : lab.toString(), pkg});
        }
        if (pairs.isEmpty()) {
            toast("一个应用都没列出来（包可见性受限？）");
            return;
        }
        Collections.sort(pairs, new Comparator<String[]>() {
            public int compare(String[] a, String[] b) {
                return a[0].compareToIgnoreCase(b[0]);
            }
        });
        final String[] items = new String[pairs.size()];
        for (int i = 0; i < pairs.size(); i++) {
            items[i] = pairs.get(i)[0] + "\n" + pairs.get(i)[1];
        }
        new AlertDialog.Builder(this)
                .setTitle("选目标 App")
                .setItems(items, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        String pkg = pairs.get(which)[1];
                        sp.edit().putString("target", pkg).apply();
                        Logs.add("目标 App 设为 " + pkg);
                        WatchService svc = WatchService.inst;
                        if (svc != null) svc.onSettingsChanged();
                        refreshUi();
                    }
                })
                .show();
    }

    private void manualTarget() {
        final EditText et = new EditText(this);
        et.setText(sp.getString("target", ""));
        et.setTextColor(Ui.TEXT);
        new AlertDialog.Builder(this)
                .setTitle("包名")
                .setView(et)
                .setPositiveButton("确定", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        String pkg = et.getText().toString().trim();
                        if (pkg.isEmpty()) return;
                        sp.edit().putString("target", pkg).apply();
                        Logs.add("目标 App 手工设为 " + pkg);
                        WatchService svc = WatchService.inst;
                        if (svc != null) svc.onSettingsChanged();
                        refreshUi();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
