package com.gzist.kebiao;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import java.io.OutputStream;
import java.util.Calendar;

/**
 * 课表实时活动服务（流体云 / 灵动岛 / 常驻通知）
 *
 * 完整生命周期（按课表时间触发，不用固定 60 秒定时器）：
 *   课前 20 分钟 ~ 课前 5 分钟：倒计时 + 「X 分钟后：课程名 @ 教室」
 *   课前 5 分钟 ~ 上课：          「即将上课」
 *   上课中：                      进度条 + 「课程 23/45 分钟」
 *   下课前 3 分钟：               「即将下课」
 *   下课：                        自动消失
 *
 * Android 16 上通过 Live Updates（ProgressStyle）申请流体云/实时活动展示，
 * 不支持时退化成普通常驻通知；两者都是前台服务通知，不会崩。
 */
public class FluidCloudService extends Service {

    static final int NOTIF_ID = 880001;
    private static final long PRE_MS = 20L * 60 * 1000;   // 课前提醒窗口

    private final Handler h = new Handler(Looper.getMainLooper());
    private final Runnable tick = this::render;
    private final Runnable endTick = this::finishNow;

    private BroadcastReceiver timeRx;
    /** 课程起止的「时:分」（当天分钟数），用于系统时间跳变后重建时间窗 */
    private int startHm = -1;
    private int endHm = -1;
    /** 测试卡片：使用传入的绝对时间窗，不做「今天+时:分」校正 */
    private boolean demo;

    private boolean fgStarted;
    private boolean muteTest;
    private long startMs;
    private long endMs;
    private long restoreAt;
    private String name = "";
    private String room = "";
    private String teacher = "";
    private String simpleTitle = "";
    private String simpleText = "";

    private boolean alive;

    @Override
    public void onCreate() {
        super.onCreate();
        // 系统改时间 / 改时区时立即重建时间窗并刷新，避免倒计时与真实上课时间错位
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_TIME_CHANGED);
        f.addAction(Intent.ACTION_TIMEZONE_CHANGED);
        f.addAction(Intent.ACTION_DATE_CHANGED);
        timeRx = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                if (!alive) return;
                h.removeCallbacks(tick);
                render();
            }
        };
        registerReceiver(timeRx, f);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if ("com.gzist.kebiao.STOP".equals(intent.getAction())) {
            finishNow();
            return START_NOT_STICKY;
        }
        Notif.ensureChannels(this);

        long now = System.currentTimeMillis();
        boolean newMuteTest = intent.getBooleanExtra("mute_test", false);
        boolean newDemo = intent.getBooleanExtra("demo", false);
        long newStart = intent.getLongExtra("start", 0L);
        // 串课冲突（教务数据异常或调休导致两门课时间重叠）：先到者占卡片，
        // 后到的重叠课程直接忽略，避免状态栏文字在两条通知间来回跳
        if (!newDemo && alive && !muteTest && !newMuteTest
                && now >= startMs && now < endMs && newStart < endMs) {
            return START_NOT_STICKY;
        }
        demo = newDemo;
        muteTest = intent.getBooleanExtra("mute_test", false);
        name = intent.getStringExtra("name");
        if (name == null) name = "";
        room = intent.getStringExtra("room");
        if (room == null) room = "";
        teacher = intent.getStringExtra("teacher");
        if (teacher == null) teacher = "";
        startMs = intent.getLongExtra("start", 0L);
        endMs = intent.getLongExtra("end", 0L);
        restoreAt = intent.getLongExtra("restore_ms", 0L) > 0
                ? now + intent.getLongExtra("restore_ms", 0L) : 0L;
        simpleTitle = intent.getStringExtra("title");
        simpleText = intent.getStringExtra("text");

        if (muteTest) {
            // 测试静音：服务只负责 60 秒后恢复铃声
            startMs = now;
            endMs = restoreAt > 0 ? restoreAt : now + 60000L;
            if (simpleTitle == null) simpleTitle = "测试静音中";
            if (simpleText == null) simpleText = "铃声已静音，稍后自动恢复";
        } else {
            // 兼容旧闹钟：只有 at 时按 45 分钟一节课处理
            if (startMs <= 0) startMs = intent.getLongExtra("at", now);
            if (endMs <= startMs) {
                endMs = intent.getLongExtra("end_at", 0L);
                if (endMs <= startMs) endMs = startMs + 45L * 60 * 1000;
            }
        }
        if (endMs <= now) endMs = now + 1000L;
        if (!muteTest && !demo) {
            startHm = hm(startMs);
            endHm = hm(endMs);
        }

        h.removeCallbacksAndMessages(null);
        alive = true;
        render();
        if (muteTest && restoreAt > 0) {
            h.postDelayed(this::restoreMute, Math.max(500L, restoreAt - now));
        }
        return START_NOT_STICKY;
    }

    private static int hm(long ms) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(ms);
        return c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE);
    }

    /**
     * 用「今天的日期 + 记录的时:分」重建课程时间窗。
     * 用户手动改时间或跨时区后，旧的绝对毫秒值会与真实上课时刻错位，这里每次渲染都校正。
     */
    private void rebuildWindow() {
        if (startHm < 0 || endHm < 0) return;
        Calendar c = Calendar.getInstance();
        c.set(Calendar.HOUR_OF_DAY, startHm / 60);
        c.set(Calendar.MINUTE, startHm % 60);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        long s = c.getTimeInMillis();
        c.set(Calendar.HOUR_OF_DAY, endHm / 60);
        c.set(Calendar.MINUTE, endHm % 60);
        long e = c.getTimeInMillis();
        if (e <= s) e += 86400000L;  // 跨零点
        startMs = s;
        endMs = e;
    }

    /** 教室 · 教师 */
    private String where() {
        String s = room == null ? "" : room;
        if (teacher != null && !teacher.isEmpty()) {
            s = s.isEmpty() ? teacher : s + " · " + teacher;
        }
        return s;
    }

    /** 胶囊短文本最多 4 个字，保证不被系统截断 */
    private String briefName() {
        if (name == null || name.isEmpty()) return "上课";
        return name.length() <= 4 ? name : name.substring(0, 4);
    }

    /** 状态栏胶囊上的短文本：教室优先（路上最需要看的），没有教室再退回课程名 */
    private String chip() {
        String s = room == null ? "" : room.trim();
        int sp = s.lastIndexOf(' ');
        if (sp >= 0 && sp < s.length() - 1) s = s.substring(sp + 1);  // 去掉校区前缀
        if (s.isEmpty()) s = teacher == null ? "" : teacher.trim();
        if (s.isEmpty()) return briefName();
        return s.length() <= 6 ? s : s.substring(0, 6);
    }

    /** 点击通知/胶囊回到课表 */
    private PendingIntent openIntent() {
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return PendingIntent.getActivity(this, 880004, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** 按当前时间生成/刷新通知 */
    private void render() {
        // 每次渲染都用「今天 + 时:分」校正时间窗，系统改时间/时区后自动复原
        if (!muteTest && !demo) rebuildWindow();
        long now = System.currentTimeMillis();
        if (now >= endMs) {
            finishNow();
            return;
        }
        String title;
        String text;
        String sub = null;
        long milestone;
        int progress = -1;
        String critical;

        if (muteTest) {
            title = simpleTitle;
            text = simpleText;
            milestone = endMs;
            critical = "测试静音";
        } else if (now < startMs) {
            long left = startMs - now;
            // 流体云卡片只显示标题 + 倒计时 + subText：标题给完整课程名，
            // 教室/教师必须放进 subText，否则系统会丢掉（contentText 不展示）。
            // 时间数字交给系统 Chronometer；「即将上课」只在课前 5 分钟内出现，
            // 且上课整点会强制刷新一次，不会停在过期文案上。
            title = name.isEmpty() ? "上课提醒" : name;
            // 课前 5 分钟内点明「即将上课」；其余时段保持课程名，避免标题过长被截断
            if (!name.isEmpty() && left <= 5L * 60 * 1000) title = "即将上课 · " + name;
            text = where();
            sub = where();
            critical = chip();
            milestone = startMs;
            progress = (int) Math.max(0, Math.min(100, 100 - left * 100 / PRE_MS));
        } else {
            long total = Math.max(1L, endMs - startMs);
            long elapsed = now - startMs;
            progress = (int) Math.max(0, Math.min(100, elapsed * 100 / total));
            title = name.isEmpty() ? "上课中" : name;
            text = where();
            sub = where();
            critical = chip();
            milestone = endMs;
        }

        Notification.Builder b = new Notification.Builder(this, Notif.liveChannel())
                .setSmallIcon(R.drawable.ic_stat_class)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setAutoCancel(false)
                // 课前橙色、上课中蓝色，一眼区分状态
                .setColor(!muteTest && now < startMs ? 0xFFFF8A00 : 0xFF2F6FED)
                .setCategory(now >= startMs && !muteTest
                        ? Notification.CATEGORY_PROGRESS : Notification.CATEGORY_REMINDER)
                .setContentIntent(openIntent());
        // 锁屏是否隐藏内容交给系统开关，这里始终按公开渠道展示
        b.setVisibility(Notification.VISIBILITY_PUBLIC);
        // Android 12+ 默认会延迟约 10 秒才展示前台服务通知（防打扰），
        // 上课倒计时有明确时间点，必须立即显示
        if (Build.VERSION.SDK_INT >= 31) {
            b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        // 教室 · 教师只放在 subText（ColorOS 卡片只展示这一行）
        if (sub != null && !sub.isEmpty()) b.setSubText(sub);
        // 倒计时：课前距上课、上课中距下课；Android 16 再尝试升级为实时活动
        b.setWhen(milestone).setShowWhen(true)
                .setUsesChronometer(true).setChronometerCountDown(true);
        // 不支持实时活动的系统用大文本展开，避免内容被截断
        if (Build.VERSION.SDK_INT < 36) {
            b.setStyle(new Notification.BigTextStyle()
                    .bigText(sub == null || sub.isEmpty() ? text : sub));
        }
        LiveUpdate.apply(b, progress, critical);
        // 常驻通知不能左右滑掉，给一个「结束」按钮
        Intent stop = new Intent(this, FluidCloudService.class)
                .setAction("com.gzist.kebiao.STOP");
        PendingIntent sp = PendingIntent.getService(this, 880002, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        b.addAction(new Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_stat_class), "结束", sp).build());
        // 一键查看今天课表（展开卡片上的快捷按钮）
        Intent today = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent tp = PendingIntent.getActivity(this, 880005, today,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        b.addAction(new Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_stat_class), "查看今天", tp).build());
        // 临时静音：走 MuteReceiver 的 force 路径，下课时由本服务恢复
        Intent mute = new Intent(this, MuteReceiver.class)
                .putExtra("act", "mute").putExtra("force", true);
        PendingIntent mp = PendingIntent.getBroadcast(this, 880006, mute,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        b.addAction(new Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_stat_class), "静音", mp).build());

        Notification n = b.build();
        if (!fgStarted) {
            fgStarted = true;
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, n,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } else {
            NotificationManager nm =
                    (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ID, n);
        }

        if (!muteTest) {
            h.removeCallbacks(tick);
            long total = Math.max(1L, endMs - startMs);
            long period = Math.max(2000L, Math.min(30000L, total / 20));
            long next = now + period;
            // 上课整点必须精确刷新一次：否则跨过 startMs 后倒计时会停在 00:00，
            // 直到下一个刷新周期才切到「距下课」，看起来就是时间不走
            if (now < startMs) next = Math.min(next, startMs + 150L);
            h.postDelayed(tick, Math.max(500L, next - now));
        }
        // 下课时刻跟随校正后的时间窗重新排定
        h.removeCallbacks(endTick);
        h.postDelayed(endTick, Math.max(1000L, endMs - now));
    }

    private void restoreMute() {
        try {
            Intent i = new Intent(this, MuteReceiver.class);
            i.putExtra("act", "restore");
            i.putExtra("force", true);
            sendBroadcast(i);
        } catch (Exception ignored) {
        }
    }

    private void finishNow() {
        alive = false;
        try {
            NotificationManager nm =
                    (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIF_ID);
            stopForeground(true);
            // 若紧接着又有新课启动(startService 早于 onDestroy)，复用同一实例时必须
            // 重新 startForeground，否则会触发 ForegroundServiceDidNotStartInTime 崩溃
            fgStarted = false;
        } catch (Exception ignored) {
        }
        h.removeCallbacksAndMessages(null);
        // 卡片上手动「静音」的恢复点：下课即恢复（自动静音另有闹钟，重复恢复无副作用）
        if (!demo && getSharedPreferences(Str.prefs(), MODE_PRIVATE)
                .getBoolean("mute_active", false)) {
            restoreMute();
        }
        stopSelf();
    }

    @Override
    public void onDestroy() {
        alive = false;
        h.removeCallbacksAndMessages(null);
        if (timeRx != null) {
            try {
                unregisterReceiver(timeRx);
            } catch (Exception ignored) {
            }
            timeRx = null;
        }
        super.onDestroy();
    }
}
