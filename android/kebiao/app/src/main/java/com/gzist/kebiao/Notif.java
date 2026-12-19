package com.gzist.kebiao;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.os.Build;

/**
 * 通知渠道统一处理。
 * 只保留两个渠道（实时活动 / 上课提醒）：
 * 锁屏是否隐藏详情交给系统「锁屏隐藏通知内容」开关，不再自建私密渠道，
 * 避免系统设置里出现 4 个语义重复的类别。
 */
final class Notif {

    private static final String CH_REMIND = "class_reminder_v2";
    private static final String CH_LIVE = "class_live_v1";
    /** 旧版本遗留渠道（私密渠道已废弃），建渠道时顺手清掉 */
    private static final String[] OLD_CHANNELS = {
            "class_reminder", "class_reminder_v2_private", "class_live_v1_private"};

    private Notif() {
    }

    /** 普通提醒渠道 */
    static String remindChannel() {
        return CH_REMIND;
    }

    /** 实时活动 / 流体云渠道 */
    static String liveChannel() {
        return CH_LIVE;
    }

    /** 确保渠道存在（幂等，不删除重建，避免清掉用户设置） */
    static void ensureChannels(Context ctx) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm =
                (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        for (String old : OLD_CHANNELS) {
            if (nm.getNotificationChannel(old) != null) nm.deleteNotificationChannel(old);
        }
        NotificationChannel remind = new NotificationChannel(
                CH_REMIND, "上课提醒", NotificationManager.IMPORTANCE_HIGH);
        remind.setLockscreenVisibility(android.app.Notification.VISIBILITY_PUBLIC);
        remind.setShowBadge(true);
        nm.createNotificationChannel(remind);

        NotificationChannel live = new NotificationChannel(
                CH_LIVE, "实时活动", NotificationManager.IMPORTANCE_HIGH);
        live.setLockscreenVisibility(android.app.Notification.VISIBILITY_PUBLIC);
        live.setShowBadge(false);
        nm.createNotificationChannel(live);
    }
}
