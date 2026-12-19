package com.gzist.kebiao;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.TreeSet;

/**
 * 课前提醒 / 上课自动静音的闹钟排定（纯本地展开，不请求教务）。
 *
 * 范围：教务本周 + 之后两周，未来周用首次登录缓存的整学期课程按 zcd 展开；
 * 开机或应用更新后由 BootReceiver 用同一份缓存重排，避免闹钟被系统清空后失效。
 */
final class Reminders {

    static final String[] PERIOD_START = {"", "08:20", "09:15", "10:20", "11:15",
            "14:00", "14:55", "16:00", "16:55", "18:40", "19:35"};
    static final String[] PERIOD_END = {"", "09:05", "10:00", "11:05", "12:00",
            "14:45", "15:40", "16:45", "17:40", "19:25", "20:00"};
    static final int N_PERIOD = 10;
    static final int REMIND_MIN = 20;

    private static final int MAX_WEEK = 30;
    private static final int WEEKS_AHEAD = 2;
    private static final int MUTE_REQ = 100000;
    private static final int MUTE_END_OFFSET = 50000;

    private static final String KEY_USER = "sched_user";
    private static final String KEY_WEEK = "sched_week";
    private static final String KEY_MONDAY = "sched_monday";

    private Reminders() {
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(Str.prefs(), Context.MODE_PRIVATE);
    }

    /** 学期起始周的周一（起始日由教务数据动态推算，见 KbEngine.semStartMs） */
    static Calendar mondayOf(int week) {
        Calendar m = Calendar.getInstance();
        m.setTimeInMillis(KbEngine.semStartMs());
        m.add(Calendar.DAY_OF_YEAR, (week - 1) * 7);
        return m;
    }

    /** 重排全部闹钟：以 baseWeek 为教务本周，向后多排 WEEKS_AHEAD 周 */
    static void schedule(Context ctx, String user, int baseWeek,
                         List<KbEngine.Course> baseCourses, boolean autoMute) {
        cancelAll(ctx);
        scheduleWeeks(ctx, user, baseWeek, baseCourses, autoMute);
    }

    /** 开机 / 应用更新后：闹钟已被系统清空，用本地缓存重排 */
    static void reschedule(Context ctx) {
        SharedPreferences p = prefs(ctx);
        String user = p.getString(KEY_USER, "");
        int baseWeek = p.getInt(KEY_WEEK, 0);
        if (user.isEmpty() || baseWeek <= 0) return;
        scheduleWeeks(ctx, user, expectedWeek(p, baseWeek), null,
                p.getBoolean("auto_mute", false));
    }

    /** 打开 App 时调用：只有跨周了才重排，避免每次启动都动闹钟 */
    static void rescheduleIfStale(Context ctx) {
        SharedPreferences p = prefs(ctx);
        String user = p.getString(KEY_USER, "");
        int baseWeek = p.getInt(KEY_WEEK, 0);
        if (user.isEmpty() || baseWeek <= 0) return;
        int nowWeek = expectedWeek(p, baseWeek);
        if (nowWeek <= baseWeek) return;
        scheduleWeeks(ctx, user, nowWeek, null, p.getBoolean("auto_mute", false));
    }

    /** 调度时记录的是 baseWeek 的周一；按自然周推算现在应该是第几周 */
    private static int expectedWeek(SharedPreferences p, int baseWeek) {
        long monday = p.getLong(KEY_MONDAY, 0L);
        if (monday <= 0) return baseWeek;
        long passed = (System.currentTimeMillis() - monday) / (7L * 24 * 3600 * 1000);
        if (passed <= 0) return baseWeek;
        return (int) Math.min(MAX_WEEK, baseWeek + passed);
    }

    private static void scheduleWeeks(Context ctx, String user, int baseWeek,
                                      List<KbEngine.Course> baseCourses, boolean autoMute) {
        if (baseWeek <= 0) return;
        KbEngine.loadSemStart(ctx);  // 保证使用最新缓存的学期起始日
        SharedPreferences p = prefs(ctx);
        p.edit()
                .putString(KEY_USER, user)
                .putInt(KEY_WEEK, baseWeek)
                .putLong(KEY_MONDAY, mondayOf(baseWeek).getTimeInMillis())
                .apply();
        int last = Math.min(MAX_WEEK, baseWeek + WEEKS_AHEAD);
        for (int w = baseWeek; w <= last; w++) {
            List<KbEngine.Course> cs;
            if (w == baseWeek && baseCourses != null && !baseCourses.isEmpty()) {
                cs = baseCourses;
            } else {
                cs = coursesOfWeek(p, user, w, baseCourses);
            }
            if (!cs.isEmpty()) scheduleWeek(ctx, w, cs, autoMute);
        }
    }

    /** 某一周的课程：整学期缓存按 zcd 展开优先，其次该周缓存，最后用基准周课程过滤 */
    private static List<KbEngine.Course> coursesOfWeek(SharedPreferences p, String user,
                                                       int week,
                                                       List<KbEngine.Course> baseCourses) {
        try {
            String s = p.getString("term_" + user, "");
            if (!s.isEmpty()) {
                List<KbEngine.Course> out =
                        filterWeek(KbEngine.fromJson(new JSONObject(s)).courses, week);
                if (!out.isEmpty()) return out;
            }
        } catch (Exception ignored) {
        }
        try {
            String s = p.getString("cache_" + user + "_" + week, "");
            if (!s.isEmpty()) {
                List<KbEngine.Course> out =
                        KbEngine.fromJson(new JSONObject(s).getJSONObject("data")).courses;
                if (!out.isEmpty()) return out;
            }
        } catch (Exception ignored) {
        }
        return baseCourses == null ? new ArrayList<>() : filterWeek(baseCourses, week);
    }

    private static List<KbEngine.Course> filterWeek(List<KbEngine.Course> list, int week) {
        List<KbEngine.Course> out = new ArrayList<>();
        if (list == null) return out;
        for (KbEngine.Course c : list) {
            TreeSet<Integer> ws = Ics.weeksOf(c.zcd);
            if (ws.isEmpty() || ws.contains(week)) out.add(c);
        }
        return out;
    }

    /** 排定某一周：课前提醒 + （开启时）上课静音 / 下课恢复 */
    private static void scheduleWeek(Context ctx, int week, List<KbEngine.Course> courses,
                                     boolean autoMute) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        Calendar monday = mondayOf(week);
        long now = System.currentTimeMillis();
        for (KbEngine.Course c : courses) {
            if (c.day < 1 || c.day > 7 || c.start < 1 || c.start > N_PERIOD) continue;
            Calendar day = (Calendar) monday.clone();
            day.add(Calendar.DAY_OF_YEAR, c.day - 1);

            Calendar st = (Calendar) day.clone();
            if (!setClock(st, PERIOD_START[c.start])) continue;
            int endPeriod = Math.min(Math.max(c.end, c.start), N_PERIOD);
            Calendar en = (Calendar) day.clone();
            if (!setClock(en, PERIOD_END[endPeriod])) continue;

            long startMs = st.getTimeInMillis();
            long endMs = en.getTimeInMillis();
            if (endMs <= now) continue;   // 这一节已经下课

            int code = week * 200 + c.day * 16 + c.start;
            long remindAt = startMs - REMIND_MIN * 60 * 1000L;
            if (remindAt > now) {
                String loc = ((c.campus.isEmpty() ? "" : c.campus + " ") + c.room).trim();
                String text = c.name + "  " + PERIOD_START[c.start] + " 开始"
                        + (loc.isEmpty() ? "" : " @" + loc);
                Intent i = new Intent(ctx, ReminderReceiver.class);
                i.putExtra("text", text);
                i.putExtra("id", code);
                i.putExtra("at", startMs);
                i.putExtra("lead", REMIND_MIN);
                i.putExtra("start", startMs);
                i.putExtra("end", endMs);
                i.putExtra("name", c.name);
                i.putExtra("room", loc);
                i.putExtra("teacher", c.teacher);
                setExact(am, remindAt, PendingIntent.getBroadcast(ctx, code, i,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
            }

            if (autoMute) {
                if (startMs > now) setMute(am, ctx, MUTE_REQ + code, startMs, "mute");
                if (endMs > now) setMute(am, ctx, MUTE_REQ + MUTE_END_OFFSET + code, endMs, "restore");
            }
        }
    }

    /** 无精确闹钟权限时退化为普通闹钟 */
    private static void setExact(AlarmManager am, long at, PendingIntent pi) {
        try {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
        } catch (SecurityException se) {
            am.set(AlarmManager.RTC_WAKEUP, at, pi);
        }
    }

    private static void setMute(AlarmManager am, Context ctx, int code, long at, String act) {
        Intent i = new Intent(ctx, MuteReceiver.class);
        i.putExtra("act", act);
        setExact(am, at, PendingIntent.getBroadcast(ctx, code, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
    }

    /** 把 "HH:mm" 写进 Calendar，格式异常返回 false */
    private static boolean setClock(Calendar cal, String hm) {
        try {
            String[] p = hm.split(":");
            cal.set(Calendar.HOUR_OF_DAY, Integer.parseInt(p[0]));
            cal.set(Calendar.MINUTE, Integer.parseInt(p[1]));
            cal.set(Calendar.SECOND, 0);
            cal.set(Calendar.MILLISECOND, 0);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 切换账号时调用：取消旧账号排定的全部闹钟并清掉排程状态，避免到点推旧账号的课 */
    static void clearScheduleState(Context ctx) {
        cancelAll(ctx);
        prefs(ctx).edit().remove(KEY_USER).remove(KEY_WEEK).remove(KEY_MONDAY).apply();
    }

    /** 清掉所有课前提醒 + 静音闹钟（周次 1-20 全量） */
    static void cancelAll(Context ctx) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        for (int w = 1; w <= MAX_WEEK; w++) {
            for (int d = 1; d <= 7; d++) {
                for (int p = 1; p <= N_PERIOD; p++) {
                    cancel(ctx, am, w * 200 + d * 16 + p, ReminderReceiver.class);
                }
            }
        }
        cancelMute(ctx);
    }

    /** 只清静音闹钟（关闭「上课自动静音」时用，提醒保持不动） */
    static void cancelMute(Context ctx) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        for (int w = 1; w <= MAX_WEEK; w++) {
            for (int d = 1; d <= 7; d++) {
                for (int p = 1; p <= N_PERIOD; p++) {
                    int code = w * 200 + d * 16 + p;
                    cancel(ctx, am, MUTE_REQ + code, MuteReceiver.class);
                    cancel(ctx, am, MUTE_REQ + MUTE_END_OFFSET + code, MuteReceiver.class);
                }
            }
        }
    }

    private static void cancel(Context ctx, AlarmManager am, int code, Class<?> receiver) {
        PendingIntent old = PendingIntent.getBroadcast(ctx, code,
                new Intent(ctx, receiver),
                PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
        if (old != null) {
            am.cancel(old);
            old.cancel();
        }
    }
}
