package com.gzist.kebiao;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** 上课/下课边界触发一次组件刷新，避免轮询 */
public class WidgetTickReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context ctx, Intent intent) {
        KbWidgetProvider.refreshAll(ctx);
    }
}
