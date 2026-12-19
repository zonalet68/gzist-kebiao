package com.gzist.kebiao;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;
import android.widget.Toast;

/**
 * 全局崩溃兜底：教务接口数据异常导致的未捕获异常，不再直接闪退，
 * 而是重启回课表页（数据全在本地缓存，重启后照常显示）。
 * 15 秒内二次崩溃说明是启动即崩的确定性错误，交回系统处理，避免无限重启。
 */
final class CrashGuard {

    private static final String KEY_LAST = "crash_last_ms";
    private static final String KEY_RECOVER = "crash_recovered";
    private static final long LOOP_WINDOW = 15000L;

    private CrashGuard() {
    }

    private static boolean installed = false;

    static synchronized void install(Context ctx) {
        if (installed) return;   // 幂等：Activity 重建时不要重复包裹异常处理器链
        installed = true;
        final Context app = ctx.getApplicationContext();
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                SharedPreferences p = app.getSharedPreferences(Str.prefs(), Context.MODE_PRIVATE);
                long now = System.currentTimeMillis();
                boolean repeat = now - p.getLong(KEY_LAST, 0) < LOOP_WINDOW;
                p.edit().putLong(KEY_LAST, now).putBoolean(KEY_RECOVER, true).apply();
                Log.e("Kebiao", "未捕获异常: " + e);
                if (repeat) {
                    // 连续崩溃：不自动重启，交回系统默认处理
                    p.edit().remove(KEY_RECOVER).apply();
                    if (prev != null) prev.uncaughtException(t, e);
                    return;
                }
                Intent i = new Intent(app, MainActivity.class);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                app.startActivity(i);
                // 结束当前进程，由系统拉起干净实例；登录态与课表缓存都在磁盘，不会丢
                Process.killProcess(Process.myPid());
                System.exit(1);
            } catch (Throwable ignored) {
                if (prev != null) prev.uncaughtException(t, e);
            }
        });
    }

    /** 崩溃恢复后回到首页时提示一次 */
    static void noticeIfRecovered(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences(Str.prefs(), Context.MODE_PRIVATE);
        if (!p.getBoolean(KEY_RECOVER, false)) return;
        p.edit().remove(KEY_RECOVER).apply();
        Context app = ctx.getApplicationContext();
        new Handler(Looper.getMainLooper()).post(() -> Toast.makeText(app,
                "上课数据加载异常，已自动恢复（可下拉刷新重试）", Toast.LENGTH_LONG).show());
    }
}
