package com.gzist.kebiao;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.AudioManager;

/**
 * 上课/下课静音切换
 * 只调 STREAM_RING（铃声）音量：不调用 setRingerMode、不碰免打扰、不动震动/通知/媒体音量。
 * 上课开始记录当前铃声音量并置 0，下课恢复；若期间用户手动改过音量，则以用户为准不覆盖。
 */
public class MuteReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context ctx, Intent intent) {
        try {
            SharedPreferences p = ctx.getSharedPreferences(Str.prefs(), 0);
            // force=true 用于功能面板里的「测试静音」，不依赖自动静音开关
            boolean force = intent.getBooleanExtra("force", false);
            if (!force && !p.getBoolean("auto_mute", false)) return;
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;

            String act = intent.getStringExtra("act");
            if ("mute".equals(act)) {
                int ring = am.getStreamVolume(AudioManager.STREAM_RING);
                // 已经是 0 就不记录，避免下课后误恢复成 0
                if (ring == 0) return;
                p.edit().putInt("mute_ring_prev", ring)
                        .putBoolean("mute_active", true).apply();
                am.setStreamVolume(AudioManager.STREAM_RING, 0, 0);
            } else {
                if (!p.getBoolean("mute_active", false)) return;
                int nowRing = am.getStreamVolume(AudioManager.STREAM_RING);
                int prev = p.getInt("mute_ring_prev", -1);
                // 上课期间用户手动调过音量（不再是 0）就尊重用户，不恢复旧值
                if (nowRing == 0 && prev > 0) {
                    int max = am.getStreamMaxVolume(AudioManager.STREAM_RING);
                    am.setStreamVolume(AudioManager.STREAM_RING, Math.min(prev, max), 0);
                }
                p.edit().putBoolean("mute_active", false)
                        .remove("mute_ring_prev").apply();
            }
        } catch (Exception ignored) {
            // 部分机型锁死铃声音量时静默失败，不影响其他功能
        }
    }
}
