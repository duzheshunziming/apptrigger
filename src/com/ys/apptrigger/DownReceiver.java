package com.ys.apptrigger;

import com.ys.kit.Logs;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

/** 熄屏宽限到点的那个闹钟：走统一入口（Coordinator 的 desired=DOWN）。只响一次，不是轮询 */
public class DownReceiver extends BroadcastReceiver {
    static final String ACTION_DOWN_ALARM = "com.ys.apptrigger.DOWN_ALARM";

    @Override
    public void onReceive(Context ctx, Intent intent) {
        WatchService s = WatchService.inst;
        if (s != null) {
            s.handleGraceExpired();
            return;
        }
        // 服务实例没了：把权威 desired 写成 DOWN + 重建镜像，再把服务拉起来收尾
        SharedPreferences sp = ctx.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
        Logs.add("熄屏宽限闹钟到点，但服务实例没了 → 先写 desired=DOWN 再拉服务");
        try {
            OperationJournal j = new OperationJournal(ctx);
            OperationJournal.Authority a = j.authority();
            int grace = sp.getInt("grace", 5);
            if (grace >= 0 && OperationJournal.UP.equals(a.desired)) {
                j.updateAuthority(OperationJournal.DOWN, a.wakeLockMode);
                j.writeMirror();
                Logs.add("已写 desired=DOWN（gen " + j.authority().generation + "）");
            }
            if (sp.getBoolean("enabled", false)) WatchService.start(ctx);
        } catch (Throwable t) {
            Logs.add("✗ 处理宽限闹钟失败: " + t);
        }
    }
}
