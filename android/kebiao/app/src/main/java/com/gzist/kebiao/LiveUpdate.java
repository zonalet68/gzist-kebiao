package com.gzist.kebiao;

import android.app.Notification;
import android.os.Build;
import android.util.Log;

/**
 * Android 16（API 36）Live Updates 适配。
 * 编译环境是 API 34，无法直接引用 ProgressStyle，因此这里用反射调用；
 * 不支持的系统/机型上所有调用都会静默失败，自动退化到普通常驻通知。
 */
final class LiveUpdate {

    private static final String TAG = "LiveUpdate";

    private LiveUpdate() {
    }

    static boolean supported() {
        return Build.VERSION.SDK_INT >= 36;
    }

    /**
     * 尝试把通知标记成实时活动（流体云 / 灵动岛胶囊优先拾取）。
     *
     * @param progress 0-100，负数表示不展示进度条
     */
    static void apply(Notification.Builder b, int progress, String shortText) {
        if (!supported()) return;
        if (progress >= 0) {
            try {
                Class<?> cls = Class.forName("android.app.Notification$ProgressStyle");
                Object style = cls.getConstructor().newInstance();
                cls.getMethod("setProgress", int.class)
                        .invoke(style, Math.max(0, Math.min(100, progress)));
                b.setStyle((Notification.Style) style);
            } catch (Throwable t) {
                Log.w(TAG, "ProgressStyle failed: " + t.getMessage());
            }
        }
        // 状态栏胶囊上的短文本
        try {
            Notification.Builder.class.getMethod("setShortCriticalText", String.class)
                    .invoke(b, shortText);
        } catch (Throwable t) {
            Log.w(TAG, "setShortCriticalText failed: " + t.getMessage());
        }
        // 申请升级为「持续进行中」的实时活动
        try {
            Notification.Builder.class.getMethod("setRequestPromotedOngoing", boolean.class)
                    .invoke(b, true);
        } catch (Throwable t) {
            Log.w(TAG, "setRequestPromotedOngoing failed: " + t.getMessage());
        }
        // 兼容写法：androidx 的 setRequestPromotedOngoing 实际就是写这两个 extra
        try {
            android.os.Bundle ex = b.getExtras();
            if (ex != null) {
                ex.putBoolean("android.requestPromotedOngoing", true);
                if (shortText != null) {
                    ex.putCharSequence("android.shortCriticalText", shortText);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "extras fallback failed: " + t.getMessage());
        }
    }
}
