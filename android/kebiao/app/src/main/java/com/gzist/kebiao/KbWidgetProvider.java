package com.gzist.kebiao;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.SystemClock;
import android.view.View;
import android.widget.RemoteViews;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.List;
import java.util.TreeSet;

/**
 * 桌面小组件：只读本地课表缓存，不联网、不额外请求教务。
 * 2x2 显示下节课/当前课与实时倒计时，4x4 显示今日全天课程。
 * 数据来源：cache_<账号>_<本周>，缺失时用 term_<账号> 按 zcd 展开当前周。
 */
public class KbWidgetProvider extends AppWidgetProvider {

    static final String ACTION_TICK = "com.gzist.kebiao.WIDGET_TICK";
    private static final int REQ_TICK = 731001;
    /** 备份闹钟：边界后 1 分钟再补刷一次，防止主闹钟被系统批量延后 */
    private static final int REQ_TICK_BACKUP = 731002;
    private static final long BACKUP_DELAY_MS = 60_000L;

    private static final int[] ROW_BOX = {R.id.row1, R.id.row2, R.id.row3,
            R.id.row4, R.id.row5, R.id.row6};
    private static final int[] ROW_TIME = {R.id.r1_time, R.id.r2_time, R.id.r3_time,
            R.id.r4_time, R.id.r5_time, R.id.r6_time};
    private static final int[] ROW_NAME = {R.id.r1_name, R.id.r2_name, R.id.r3_name,
            R.id.r4_name, R.id.r5_name, R.id.r6_name};
    private static final int[] ROW_ROOM = {R.id.r1_room, R.id.r2_room, R.id.r3_room,
            R.id.r4_room, R.id.r5_room, R.id.r6_room};
    private static final String[] DAY = {"", "周一", "周二", "周三", "周四", "周五", "周六", "周日"};

    /** 子类指定布局（2x2 / 4x4） */
    int layoutId() {
        return R.layout.widget_small;
    }

    @Override
    public void onUpdate(Context ctx, AppWidgetManager mgr, int[] ids) {
        try {
            for (int id : ids) mgr.updateAppWidget(id, build(ctx, layoutId()));
        } catch (Exception ignored) {
        }
        scheduleTick(ctx);
    }

    @Override
    public void onReceive(Context ctx, Intent intent) {
        super.onReceive(ctx, intent);
        if (ACTION_TICK.equals(intent.getAction())) refreshAll(ctx);
    }

    /** 刷新桌面上所有已添加的本应用组件 */
    static void refreshAll(Context ctx) {
        try {
            AppWidgetManager m = AppWidgetManager.getInstance(ctx);
            for (int id : m.getAppWidgetIds(new ComponentName(ctx, WidgetSmall.class))) {
                m.updateAppWidget(id, build(ctx, R.layout.widget_small));
            }
            for (int id : m.getAppWidgetIds(new ComponentName(ctx, WidgetLarge.class))) {
                m.updateAppWidget(id, build(ctx, R.layout.widget_large));
            }
        } catch (Exception ignored) {
        }
        scheduleTick(ctx);
    }

    // ==================== 数据 ====================

    private static class Item {
        int start, end;
        String name = "", room = "", teacher = "";
        long startMs, endMs;
    }

    private static class Snapshot {
        int week;
        int today;
        boolean hasData;
        List<Item> items = new ArrayList<>();
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(Str.prefs(), Context.MODE_PRIVATE);
    }

    private static int todayDay() {
        int dow = Calendar.getInstance().get(Calendar.DAY_OF_WEEK);
        return dow == Calendar.SUNDAY ? 7 : dow - 1;
    }

    /** 读取本周课表：周缓存优先，其次整学期缓存按 zcd 展开 */
    private static Snapshot load(Context ctx) {
        Snapshot s = new Snapshot();
        s.today = todayDay();
        SharedPreferences p = prefs(ctx);
        // 小组件跟当前课表档案走（同一账号多份课表时也能对上号）
        String u = p.getString("active_profile", "");
        if (u.isEmpty()) u = p.getString("active_user", "");
        if (u.isEmpty()) return s;
        KbEngine.loadSemStart(ctx);
        s.week = KbEngine.currentWeek();

        List<KbEngine.Course> raw = null;
        String wk = p.getString("cache_" + u + "_" + s.week, "");
        if (!wk.isEmpty()) raw = parseWeekly(wk);
        if (raw == null) {
            String cur = p.getString("cache_" + u, "");
            if (!cur.isEmpty()) {
                JSONObject data = parseData(cur);
                if (data != null && data.optInt("week", -1) == s.week) raw = parseCourses(data);
            }
        }
        if (raw == null) {
            String term = p.getString("term_" + u, "");
            if (!term.isEmpty()) raw = expandWeek(term, s.week);
        }
        if (raw == null) return s;

        s.hasData = true;
        long dayStart = dayStartMs();
        for (KbEngine.Course c : raw) {
            if (c == null || c.day != s.today) continue;
            if (c.start < 1 || c.start > 10 || c.end < c.start) continue;
            Item it = new Item();
            it.start = c.start;
            it.end = Math.min(c.end, 10);
            it.name = c.name.isEmpty() ? "未命名课程" : c.name;
            it.room = c.room;
            it.teacher = c.teacher;
            it.startMs = dayStart + toMin(Reminders.PERIOD_START[it.start]) * 60000L;
            it.endMs = dayStart + toMin(Reminders.PERIOD_END[it.end]) * 60000L;
            s.items.add(it);
        }
        Collections.sort(s.items, (a, b) -> a.start - b.start);
        return s;
    }

    private static JSONObject parseData(String wrapper) {
        try {
            return new JSONObject(wrapper).optJSONObject("data");
        } catch (Exception e) {
            return null;
        }
    }

    private static List<KbEngine.Course> parseWeekly(String wrapper) {
        return parseCourses(parseData(wrapper));
    }

    private static List<KbEngine.Course> parseCourses(JSONObject data) {
        if (data == null) return null;
        try {
            return KbEngine.fromJson(data).courses;
        } catch (Exception e) {
            return null;
        }
    }

    private static List<KbEngine.Course> expandWeek(String termJson, int week) {
        try {
            List<KbEngine.Course> all = KbEngine.fromJson(new JSONObject(termJson)).courses;
            List<KbEngine.Course> out = new ArrayList<>();
            for (KbEngine.Course c : all) {
                if (c == null) continue;
                TreeSet<Integer> ws = Ics.weeksOf(c.zcd);
                if (ws.isEmpty() || ws.contains(week)) out.add(c);
            }
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    private static long dayStartMs() {
        Calendar c = Calendar.getInstance();
        c.set(Calendar.HOUR_OF_DAY, 0);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }

    /** "08:20" -> 500 */
    private static int toMin(String hhmm) {
        try {
            String[] p = hhmm.split(":");
            return Integer.parseInt(p[0]) * 60 + Integer.parseInt(p[1]);
        } catch (Exception e) {
            return 0;
        }
    }

    private static String roomOf(Item it) {
        if (!it.room.isEmpty()) return it.room;
        if (!it.teacher.isEmpty()) return it.teacher;
        return "";
    }

    // ==================== 渲染 ====================

    private static PendingIntent openIntent(Context ctx, boolean openDay) {
        Intent i = new Intent(ctx, MainActivity.class);
        i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        if (openDay) i.putExtra("open_day", true);
        return PendingIntent.getActivity(ctx, openDay ? 1 : 0, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** 有没有精确闹钟权限（Android 12+ 需要用户在系统设置里允许） */
    private static boolean canExact(Context ctx) {
        if (Build.VERSION.SDK_INT < 31) return true;
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            return am != null && am.canScheduleExactAlarms();
        } catch (Exception e) {
            return false;
        }
    }

    private static String hhmm(long ms) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(ms);
        return String.format(java.util.Locale.US, "%02d:%02d",
                c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE));
    }

    /**
     * 倒计时：默认显示到秒；用户关了「秒级倒计时」就只显示「约 N 分钟」。
     * 没有精确闹钟权限且距边界不足 15 分钟时，直接显示具体时刻，
     * 避免系统延后刷新把倒计时走成负数。
     */
    private static void countdown(Context ctx, RemoteViews rv, long targetMs) {
        long now = System.currentTimeMillis();
        long diff = Math.max(0, targetMs - now);
        boolean seconds = prefs(ctx).getBoolean("widget_seconds", true);
        if (!canExact(ctx) && diff <= 15 * 60_000L) {
            rv.setChronometer(R.id.tv_count, SystemClock.elapsedRealtime() + diff, "%s", false);
            rv.setTextViewText(R.id.tv_count, hhmm(targetMs));
            return;
        }
        if (!seconds) {
            rv.setChronometer(R.id.tv_count, SystemClock.elapsedRealtime() + diff, "%s", false);
            rv.setTextViewText(R.id.tv_count, Math.max(0, (diff + 59999) / 60000) + " 分钟");
            return;
        }
        rv.setChronometer(R.id.tv_count, SystemClock.elapsedRealtime() + diff, "%s", true);
        rv.setChronometerCountDown(R.id.tv_count, true);
    }

    /** 组件配色：跟随应用，或用户在设置里指定的主题（只影响组件文字色，不改 App 主题） */
    private static void paint(Context ctx, RemoteViews rv) {
        Theme.init(ctx);                 // 只取深浅模式，不切换 App 主题
        int sel = Theme.widgetTheme(ctx);
        rv.setTextColor(R.id.tv_count, sel > 0 ? Theme.accentFor(sel - 1) : Theme.accent());
    }

    private static RemoteViews build(Context ctx, int layout) {
        Snapshot s = load(ctx);
        return layout == R.layout.widget_large ? large(ctx, s) : small(ctx, s);
    }

    private static RemoteViews small(Context ctx, Snapshot s) {
        RemoteViews rv = new RemoteViews(ctx.getPackageName(), R.layout.widget_small);
        rv.setOnClickPendingIntent(R.id.widget_root, openIntent(ctx, true));
        paint(ctx, rv);

        if (!s.hasData) {
            rv.setTextViewText(R.id.tv_title, "课表");
            rv.setTextViewText(R.id.tv_name, "打开 App 登录后显示");
            rv.setTextViewText(R.id.tv_room, "");
            rv.setViewVisibility(R.id.tv_count_label, View.GONE);
            rv.setViewVisibility(R.id.tv_count, View.GONE);
            return rv;
        }

        long now = System.currentTimeMillis();
        Item cur = null, next = null;
        for (Item it : s.items) {
            if (now >= it.startMs && now < it.endMs) cur = it;
            else if (now < it.startMs && next == null) next = it;
        }

        if (cur != null) {
            rv.setTextViewText(R.id.tv_title, "上课中 · " + DAY[s.today]);
            rv.setTextViewText(R.id.tv_name, cur.name);
            rv.setTextViewText(R.id.tv_room, roomOf(cur));
            rv.setTextViewText(R.id.tv_count_label, "距下课");
            rv.setViewVisibility(R.id.tv_count_label, View.VISIBLE);
            rv.setViewVisibility(R.id.tv_count, View.VISIBLE);
            countdown(ctx, rv, cur.endMs);
        } else if (next != null) {
            rv.setTextViewText(R.id.tv_title, "下节课 · " + DAY[s.today]);
            rv.setTextViewText(R.id.tv_name, next.name);
            rv.setTextViewText(R.id.tv_room, roomOf(next));
            rv.setTextViewText(R.id.tv_count_label, "距上课");
            rv.setViewVisibility(R.id.tv_count_label, View.VISIBLE);
            rv.setViewVisibility(R.id.tv_count, View.VISIBLE);
            countdown(ctx, rv, next.startMs);
        } else {
            rv.setTextViewText(R.id.tv_title, "第" + s.week + "周 · " + DAY[s.today]);
            rv.setTextViewText(R.id.tv_name, s.items.isEmpty() ? "今天没有课" : "今天已下课");
            rv.setTextViewText(R.id.tv_room, s.items.isEmpty() ? "" : "共 " + s.items.size() + " 节");
            rv.setViewVisibility(R.id.tv_count_label, View.GONE);
            rv.setViewVisibility(R.id.tv_count, View.GONE);
        }
        return rv;
    }

    private static RemoteViews large(Context ctx, Snapshot s) {
        RemoteViews rv = new RemoteViews(ctx.getPackageName(), R.layout.widget_large);
        rv.setOnClickPendingIntent(R.id.widget_root, openIntent(ctx, true));
        paint(ctx, rv);

        if (!s.hasData) {
            rv.setTextViewText(R.id.tv_week, "课表");
            rv.setTextViewText(R.id.tv_next, "打开 App 登录后显示今日课程");
            for (int i = 0; i < ROW_BOX.length; i++) rv.setViewVisibility(ROW_BOX[i], View.GONE);
            rv.setViewVisibility(R.id.tv_empty, View.GONE);
            return rv;
        }

        rv.setTextViewText(R.id.tv_week, "第" + s.week + "周 · " + DAY[s.today]);
        rv.setTextViewText(R.id.tv_next, nextLine(s));
        for (int i = 0; i < ROW_BOX.length; i++) {
            if (i < s.items.size()) {
                Item it = s.items.get(i);
                rv.setViewVisibility(ROW_BOX[i], View.VISIBLE);
                rv.setTextViewText(ROW_TIME[i],
                        Reminders.PERIOD_START[it.start] + "-" + Reminders.PERIOD_END[it.end]);
                rv.setTextViewText(ROW_NAME[i], it.name);
                rv.setTextViewText(ROW_ROOM[i], roomOf(it));
            } else {
                rv.setViewVisibility(ROW_BOX[i], View.GONE);
            }
        }
        rv.setViewVisibility(R.id.tv_empty, s.items.isEmpty() ? View.VISIBLE : View.GONE);
        return rv;
    }

    private static String nextLine(Snapshot s) {
        long now = System.currentTimeMillis();
        for (Item it : s.items) {
            if (now >= it.startMs && now < it.endMs) {
                return "正在上 " + it.name + " · 距下课 " + Math.max(1, (it.endMs - now) / 60000) + " 分钟";
            }
            if (now < it.startMs) {
                return "下节 " + Reminders.PERIOD_START[it.start] + " " + it.name
                        + " · " + Math.max(1, (it.startMs - now) / 60000) + " 分钟后";
            }
        }
        return s.items.isEmpty() ? "今天没有课" : "今天已无课";
    }

    // ==================== 边界刷新 ====================

    /** 在下一个上课/下课时刻刷新一次，让组件指针随课程自动切换（无轮询，省电） */
    private static void scheduleTick(Context ctx) {
        try {
            long now = System.currentTimeMillis();
            Snapshot s = load(ctx);
            Calendar mid = Calendar.getInstance();
            mid.add(Calendar.DAY_OF_YEAR, 1);
            mid.set(Calendar.HOUR_OF_DAY, 0);
            mid.set(Calendar.MINUTE, 1);
            mid.set(Calendar.SECOND, 0);
            mid.set(Calendar.MILLISECOND, 0);
            long next = mid.getTimeInMillis();
            for (Item it : s.items) {
                if (it.startMs > now) next = Math.min(next, it.startMs);
                if (it.endMs > now) next = Math.min(next, it.endMs);
            }
            if (next <= now) next = now + 1000L;
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            setTick(am, ctx, REQ_TICK, next);
            // 备份：即使主闹钟被 Doze/OEM 省电延后，1 分钟内也能把组件切到正确状态
            setTick(am, ctx, REQ_TICK_BACKUP, next + BACKUP_DELAY_MS);
        } catch (Exception ignored) {
        }
    }

    /** 精确闹钟优先；无权限时退化为一分钟窗口，避免被系统无限期批量延后 */
    private static void setTick(AlarmManager am, Context ctx, int req, long at) {
        Intent i = new Intent(ctx, WidgetTickReceiver.class).setAction(ACTION_TICK);
        PendingIntent pi = PendingIntent.getBroadcast(ctx, req, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
            try {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
                return;
            } catch (SecurityException ignored) {
                // 权限被运行时撤销，走下面的窗口闹钟
            }
        }
        am.setWindow(AlarmManager.RTC_WAKEUP, at, 60_000L, pi);
    }
}
