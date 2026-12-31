package com.ys.apptrigger;

import com.ys.kit.Logs;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

/** v0.18：等 RikkaHub 生成结束的 40 分钟硬上限闹钟（一次性，不是轮询）。到点由 WatchService 核对 token 再决定 */
public class GenCapReceiver extends BroadcastReceiver {
    static final String ACTION_GEN_CAP = "com.ys.apptrigger.GEN_CAP";
    static final String EXTRA_TOKEN = "token";

    @Override
    public void onReceive(Context ctx, Intent intent) {
        int token = intent == null ? -1 : intent.getIntExtra(EXTRA_TOKEN, -1);
        WatchService s = WatchService.inst;
        if (s != null) {
            s.handleGenCap(token);
            return;
        }
        Logs.add("生成上限闹钟到点，但服务实例没了（token " + token + "）→ 拉服务后按宽限重新走");
        SharedPreferences sp = ctx.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
        if (sp.getBoolean("enabled", false)) {
            try {
                WatchService.start(ctx);
            } catch (Throwable t) {
                Logs.add("✗ 处理生成上限闹钟失败: " + t);
            }
        }
    }
}
