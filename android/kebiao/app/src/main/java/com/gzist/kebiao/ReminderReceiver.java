package com.gzist.kebiao;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

/** 课前提醒: 闹钟到点后展示常驻倒计时（前台服务优先，失败时退回普通通知） */
public class ReminderReceiver extends BroadcastReceiver {

    private static final String TAG = "ReminderReceiver";

    @Override
    public void onReceive(Context ctx, Intent intent) {
        String text = intent.getStringExtra("text");
        if (text == null) return;
        int id = intent.getIntExtra("id", 1);
        int lead = intent.getIntExtra("lead", 20);
        long at = intent.getLongExtra("at", 0L);
        Notif.ensureChannels(ctx);

        // 优先用前台服务展示：ongoing + 倒计时，可被 ColorOS 流体云 / 小米灵动岛等抬成胶囊
        try {
            Intent si = new Intent(ctx, FluidCloudService.class);
            si.putExtra("title", "上课提醒（" + lead + " 分钟后）");
            si.putExtra("text", text);
            si.putExtra("at", at);
            si.putExtra("end_at", at);
            si.putExtra("start", intent.getLongExtra("start", at));
            si.putExtra("end", intent.getLongExtra("end", 0L));
            si.putExtra("name", intent.getStringExtra("name"));
            si.putExtra("room", intent.getStringExtra("room"));
            si.putExtra("teacher", intent.getStringExtra("teacher"));
            if (Build.VERSION.SDK_INT >= 26) {
                ctx.startForegroundService(si);
            } else {
                ctx.startService(si);
            }
            return;
        } catch (Exception e) {
            // 后台启动前台服务被系统限制时走下面的普通通知
            Log.w(TAG, "startForegroundService failed, using fallback: " + e.getMessage());
        }

        Notification.Builder b = new Notification.Builder(ctx, Notif.remindChannel())
                .setSmallIcon(R.drawable.ic_stat_class)
                .setContentTitle("上课提醒（" + lead + " 分钟后）")
                .setContentText(text)
                .setAutoCancel(true);
        if (at > 0) {
            b.setWhen(at).setShowWhen(true).setUsesChronometer(true)
                    .setChronometerCountDown(true);
        }
        NotificationManager nm =
                (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        nm.notify(id, b.build());
    }
}
