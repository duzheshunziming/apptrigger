package com.ys.apptrigger;

import com.ys.kit.Logs;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;

/**
 * 看门狗：每 15 分钟醒一次（系统调度），发现服务不在就把它拉回来。
 * 闹钟万一被厂商拦了，这是最后一道。开机后也会自动恢复（setPersisted）。
 */
public class WatchdogJobService extends JobService {
    static final int JOB_ID = 7331;

    @Override
    public boolean onStartJob(JobParameters p) {
        SharedPreferences sp = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
        if (!sp.getBoolean("enabled", false) || !sp.getBoolean("watchdog", true)) {
            cancel(this);
            return false;
        }
        if (!WatchService.alive) {
            Logs.add("看门狗：15 分钟到，服务不在 → 重新拉");
            try {
                WatchService.start(this);
            } catch (Throwable t) {
                Logs.add("看门狗直起失败（" + t + "），改排 1 秒后的闹钟");
                WatchService.scheduleRestart(this, 1000);
            }
        }
        return false;
    }

    @Override
    public boolean onStopJob(JobParameters p) {
        return true;
    }

    static void ensure(Context c) {
        try {
            JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null) return;
            JobInfo job = new JobInfo.Builder(JOB_ID, new ComponentName(c, WatchdogJobService.class))
                    .setPeriodic(15 * 60 * 1000L)
                    .setPersisted(true)
                    .build();
            js.schedule(job);
        } catch (Throwable t) {
            Logs.add("✗ 排看门狗任务失败: " + t);
        }
    }

    static void cancel(Context c) {
        try {
            JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js != null) js.cancel(JOB_ID);
        } catch (Throwable ignore) {
        }
    }
}
