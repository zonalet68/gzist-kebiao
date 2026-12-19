package com.gzist.kebiao;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** 开机 / 应用更新后重排闹钟（系统会清空已排的闹钟，这里用本地缓存恢复，不请求教务） */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context ctx, Intent intent) {
        try {
            Reminders.reschedule(ctx);
        } catch (Exception ignored) {
        }
        try {
            KbWidgetProvider.refreshAll(ctx);
        } catch (Exception ignored) {
        }
    }
}
