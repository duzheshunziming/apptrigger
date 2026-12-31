package com.ys.apptrigger;

import com.ys.kit.Logs;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

/** CommandCoordinator 的 wakeup 闹钟（opMaxLife / 重试 / 补偿限速）：到点叫协调器检查一次 */
public class WakeReceiver extends BroadcastReceiver {
    static final String ACTION_WAKEUP = "com.ys.apptrigger.WAKEUP";

    @Override
    public void onReceive(Context ctx, Intent intent) {
        WatchService s = WatchService.inst;
        if (s != null) {
            s.onWakeupAlarm();
            return;
        }
        SharedPreferences sp = ctx.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
        if (sp.getBoolean("enabled", false)) {
            Logs.add("wakeup 闹钟到了但服务不在 → 重新拉服务");
            try {
                WatchService.start(ctx);
            } catch (Throwable t) {
                Logs.add("✗ wakeup 拉服务失败: " + t);
            }
        }
    }
}
