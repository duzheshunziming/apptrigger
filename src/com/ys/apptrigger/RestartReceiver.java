package com.ys.apptrigger;

import com.ys.kit.Logs;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

/** 「卡片被划掉之后重新启动服务」那个闹钟的接收器 */
public class RestartReceiver extends BroadcastReceiver {
    static final String ACTION_RESTART = "com.ys.apptrigger.RESTART";

    @Override
    public void onReceive(Context ctx, Intent intent) {
        SharedPreferences sp = ctx.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
        if (!sp.getBoolean("enabled", false)) {
            Logs.add("自恢复闹钟响了，但跟随开关是关的");
            return;
        }
        Logs.add("自恢复闹钟响了 → 重新起服务（服务" + (WatchService.alive ? "其实还活着" : "之前没在跑") + "）");
        try {
            WatchService.start(ctx);
        } catch (Throwable t) {
            Logs.add("✗ 闹钟重启服务失败: " + t);
        }
    }
}
