package com.ys.apptrigger;

import com.ys.kit.Logs;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

/** 开机 / 装新版后，如果开关是开的就把看门服务拉回来 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        String act = intent == null ? "?" : String.valueOf(intent.getAction());
        SharedPreferences sp = ctx.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
        if (!sp.getBoolean("enabled", false)) {
            Logs.add("广播 " + act + "：跟随开关是关的，不动");
            return;
        }
        if (sp.getString("target", "").isEmpty()) {
            Logs.add("广播 " + act + "：还没选目标 App，不拉服务");
            return;
        }
        try {
            WatchService.start(ctx);
            Logs.add("广播 " + act + " → 拉起 WatchService");
        } catch (Throwable t) {
            Logs.add("✗ 自启失败: " + t);
        }
    }
}
