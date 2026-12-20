package com.gzist.kebiao;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * 课表核心逻辑 — 移植自 教务课表.py
 * 企业微信扫码登录(新版 CAS) -> 教务会话 -> 拉取本周课表
 * 2026-12-16 CAS 升级后账密登录必触发短信二次验证，密码/验证码链路已废弃
 */
public class KbEngine {

    private static final String KB_URL = Str.kb();
    private static final String JW_HOST = Str.host();

    // 学年学期按学年历自动推导，无需随学期改代码：
    // 8月~次年1月 = 上学期(xqm=3)；2~7月 = 下学期(xqm=12)；xnm 取学年起始年
    static String xnm() {
        Calendar c = Calendar.getInstance();
        return String.valueOf(c.get(Calendar.MONTH) >= Calendar.AUGUST
                ? c.get(Calendar.YEAR) : c.get(Calendar.YEAR) - 1);
    }

    static String xqm() {
        int m = Calendar.getInstance().get(Calendar.MONTH);
        return (m >= Calendar.FEBRUARY && m <= Calendar.JULY) ? "12" : "3";
    }

    public interface Callback {
        void onStatus(String msg);
        /** 登录二维码就绪（主线程显示） */
        void onQrReady(android.graphics.Bitmap bmp);
        void onSuccess(ScheduleResult result);
        void onError(String msg);
    }

    public static class Course {
        public int day;        // 1=周一 ... 7=周日
        public int start;      // 起始节次
        public int end;        // 结束节次
        public String name = "";
        public String room = "";
        public String campus = "";
        public String teacher = "";  // 教师
        public String zcd = "";      // 周次, 如 "1-16周"
        public String xf = "";       // 学分
        public String kclbmc = "";   // 课程类别
        public String jc = "";       // 节次文本, 如 "1-2节"
    }

    public static class ScheduleResult {
        public int week;
        /** 登录账号（教务 xsxx.XH），扫码登录后靠它建账号记录 */
        public String xh = "";
        public List<Course> courses = new ArrayList<>();
        /** 仅首次登录时填充: 教务返回的整学期课程(用于导出日历)，平时为 null */
        public List<Course> termCourses = null;
        /** 由教务响应反推的学期起始日(周一 00:00 毫秒)；无法推算时为 0 */
        public long semStartMs = 0;
    }

    private final HttpClient http = new HttpClient();
    private final Callback cb;

    public KbEngine(Callback cb) {
        this.cb = cb;
    }

    // ==================== 学期起始日（动态推算 + 本地缓存） ====================

    private static final String KEY_SEM_START = "sem_start_ms";
    private static volatile long semMsCache = 0;   // 0=尚未从本地加载

    /** 兜底起始日 2026-08-31(周一)：仅从未成功推算过时使用 */
    private static long defaultSemStartMs() {
        Calendar s = Calendar.getInstance();
        s.set(2026, Calendar.AUGUST, 31, 0, 0, 0);
        s.set(Calendar.MILLISECOND, 0);
        return s.getTimeInMillis();
    }

    /** App 启动 / 闹钟重排时调用：从本地缓存加载（已加载过则直接跳过） */
    public static synchronized void loadSemStart(Context ctx) {
        if (semMsCache > 0 || ctx == null) return;
        long v = ctx.getSharedPreferences(Str.prefs(), Context.MODE_PRIVATE)
                .getLong(KEY_SEM_START, 0L);
        semMsCache = validSemStart(v) ? v : defaultSemStartMs();
    }

    /** 学期起始日(周一 00:00 毫秒)；未加载/未推算过时用兜底值 */
    public static long semStartMs() {
        long v = semMsCache;
        return v > 0 ? v : defaultSemStartMs();
    }

    /**
     * 推算出新起始日后持久化（值变化才写盘，同时更新内存缓存）。
     * 起始日变更意味着周次-日期对齐整体平移：旧的按周缓存、节流时间戳、
     * 整学期缓存与提醒排程全部作废清除，避免显示上一对齐周期的课程。
     */
    public static synchronized void saveSemStart(Context ctx, long ms) {
        if (!validSemStart(ms) || ms == semStartMs()) return;
        semMsCache = ms;
        SharedPreferences p = ctx.getSharedPreferences(Str.prefs(), Context.MODE_PRIVATE);
        SharedPreferences.Editor e = p.edit().putLong(KEY_SEM_START, ms);
        for (String k : p.getAll().keySet()) {
            if (k.startsWith("cache_") || k.startsWith("last_fetch_")
                    || k.startsWith("term_") || k.startsWith("home_week_")
                    || k.startsWith("week_limit_") || k.startsWith("max_week_")
                    || k.startsWith("sched_")) {
                e.remove(k);
            }
        }
        e.apply();
    }

    /** 合理性校验：必须是周一、年份在 2020~2100 之间 */
    private static boolean validSemStart(long ms) {
        if (ms <= 0) return false;
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(ms);
        int y = c.get(Calendar.YEAR);
        return c.get(Calendar.DAY_OF_WEEK) == Calendar.MONDAY && y >= 2020 && y <= 2100;
    }

    /** 清掉推算过的学期起始日，下次同步按课程日期重新推算 */
    public static synchronized void clearSemStart(Context ctx) {
        semMsCache = 0;
        if (ctx != null) {
            ctx.getSharedPreferences(Str.prefs(), Context.MODE_PRIVATE)
                    .edit().remove(KEY_SEM_START).apply();
        }
        semMsCache = defaultSemStartMs();
    }

    /** 指定日期属于第几周（与学期起始日对齐，最小为 1） */
    public static int weekOfDate(long ms) {
        Calendar a = Calendar.getInstance();
        a.setTimeInMillis(semStartMs());
        a.set(Calendar.HOUR_OF_DAY, 0);
        a.set(Calendar.MINUTE, 0);
        a.set(Calendar.SECOND, 0);
        a.set(Calendar.MILLISECOND, 0);
        Calendar b = Calendar.getInstance();
        b.setTimeInMillis(ms);
        b.set(Calendar.HOUR_OF_DAY, 0);
        b.set(Calendar.MINUTE, 0);
        b.set(Calendar.SECOND, 0);
        b.set(Calendar.MILLISECOND, 0);
        long days = Math.round((b.getTimeInMillis() - a.getTimeInMillis()) / 86400000.0);
        return Math.max(1, (int) Math.floor(days / 7.0) + 1);
    }

    /**
     * 拉整学期（一次请求，不带 zs）：返回全学期课程 + 教务本周 + 学期起始日。
     * 本地再按 zcd 拆成每周，全部写进缓存，切周就不再请求教务了。
     */
    public ScheduleResult fetchTerm() throws Exception {
        String body = Str.pXnm() + xnm() + Str.pXqm() + xqm() + Str.pDoType() + Str.pXh() + Str.pKblx();
        HttpClient.Response r = http.postForm(KB_URL, body);
        JSONObject json = new JSONObject(r.body);
        long sem = semStartFromAllWeeks(json);
        int week = deriveWeek(json, sem > 0 ? sem : semStartMs());
        ScheduleResult res = new ScheduleResult();
        res.week = week;
        res.semStartMs = sem;
        res.termCourses = dedupe(parse(json).courses);
        res.courses = coursesInWeek(res.termCourses, week);
        if (res.courses.isEmpty()) res.courses = new ArrayList<>(res.termCourses);
        return res;
    }

    /** 取某一周的课程（按 zcd 判定；zcd 解析不出来的课在所有周都显示） */
    public static List<Course> coursesInWeek(List<Course> all, int week) {
        List<Course> out = new ArrayList<>();
        if (all == null) return out;
        for (Course c : all) {
            TreeSet<Integer> ws = weeksOf(c.zcd);
            if (ws.isEmpty() || ws.contains(week)) out.add(c);
        }
        return out;
    }

    /**
     * 解析 zcd：官方模板「1-5、7-11单、12-16双」按顿号/逗号分段，单双周只作用于本段；
     * 也兼容 1-16周、1-8周,10-16周、1-15周(单)、第3-4周、5周、2、5、8。
     */
    static TreeSet<Integer> weeksOf(String zcd) {
        TreeSet<Integer> set = new TreeSet<>();
        if (zcd == null || zcd.isEmpty()) return set;
        String s = zcd.replace(" ", "")
                .replace('（', '(').replace('）', ')')
                .replace('、', ',').replace('，', ',')
                .replace('；', ',').replace(';', ',')
                .replace('～', '-').replace('~', '-')
                .replace('—', '-').replace('－', '-');
        java.util.regex.Pattern p = java.util.regex.Pattern
                .compile("(\\d{1,2})(?:-(\\d{1,2}))?");
        for (String part : s.split(",")) {
            if (part.isEmpty()) continue;
            boolean odd = part.contains("单");
            boolean even = part.contains("双");
            java.util.regex.Matcher m = p.matcher(part);
            while (m.find()) {
                int a = Integer.parseInt(m.group(1));
                int b = m.group(2) == null ? a : Integer.parseInt(m.group(2));
                if (b < a) {
                    int t = a;
                    a = b;
                    b = t;
                }
                for (int w = a; w <= b && w <= 30; w++) {
                    if (w < 1) continue;
                    if (odd && w % 2 == 0) continue;
                    if (even && w % 2 == 1) continue;
                    set.add(w);
                }
            }
        }
        return set;
    }

    /** 当前周次：以学期起始日(动态推算)为第 1 周周一 */
    public static int currentWeek() {
        return weekOf(semStartMs());
    }

    private static int weekOf(long semMs) {
        long days = (System.currentTimeMillis() - semMs) / 86400000L;
        return (int) Math.max(1, days / 7 + 1);
    }

    public Map<String, String> getJwCookies() {
        return new HashMap<>(http.getCookiesForHost(JW_HOST));
    }

    public void setJwCookies(Map<String, String> cookies) {
        http.setCookiesForHost(JW_HOST, cookies);
    }

    /** 用现有会话拉取指定周课表；会话失效时抛异常 */
    public ScheduleResult fetchKb(int week) throws Exception {
        String body = Str.pXnm() + xnm() + Str.pXqm() + xqm() + Str.pDoType() + Str.pXh() + Str.pKblx() + Str.pZs() + week;
        HttpClient.Response r = http.postForm(KB_URL, body);
        JSONObject json = new JSONObject(r.body);
        ScheduleResult res = parse(json);
        res.week = week;
        // 单周响应课程日期都在该周内，反推出的起始日是权威的
        res.semStartMs = semStartFromWeek(json, week);
        return res;
    }

    /**
     * 拉当前周课表：只发「按周」请求（kblx=1&zs=N），不再先拉整学期。
     * 起始日由本周响应反推；若反推出的起始日让「当前是第几周」变了，
     * 按新周次重取一次即收敛。
     */
    public ScheduleResult fetchCurrentKb() throws Exception {
        int week = currentWeek();
        ScheduleResult res = fetchKb(week);
        if (res.semStartMs > 0) {
            int w2 = weekOf(res.semStartMs);
            if (w2 != week && w2 >= 1 && w2 <= 30) {
                res = fetchKb(w2);   // semStartMs 已由 fetchKb 按新周响应推算
            }
        }
        return res;
    }

    /** 不带 zs 时教务可能按"课次"返回同一门课的多次记录，去重后才是课程条目 */
    private static List<Course> dedupe(List<Course> list) {
        Map<String, Course> m = new LinkedHashMap<>();
        for (Course c : list) {
            String key = c.name + "|" + c.room + "|" + c.day + "|" + c.start + "|" + c.end
                    + "|" + c.zcd + "|" + c.teacher;
            if (!m.containsKey(key)) m.put(key, c);
        }
        return new ArrayList<>(m.values());
    }

    /** 从返回课程的日期(dateDigitSeparator)+星期(xqj)反推周次; 无课周回退本地计算 */
    private int deriveWeek(JSONObject json, long semMs) {
        try {
            JSONArray list = json.getJSONArray("kbList");
            for (int i = 0; i < list.length(); i++) {
                long monday = mondayOfItem(list.getJSONObject(i));
                if (monday > 0) {
                    long days = (monday - semMs) / 86400000L;
                    return (int) (days / 7) + 1;
                }
            }
        } catch (Exception ignored) {
        }
        return currentWeek();
    }

    /** 课程条目所在周的周一(00:00 毫秒)：实际日期按 xqj 归到周一；无效返回 0 */
    private static long mondayOfItem(JSONObject k) {
        String ds = k.optString("dateDigitSeparator", "");
        int xqj = k.optInt("xqj", 0);
        if (ds.length() != 10 || xqj < 1 || xqj > 7) return 0;
        try {
            Calendar d = Calendar.getInstance();
            d.set(Integer.parseInt(ds.substring(0, 4)),
                    Integer.parseInt(ds.substring(5, 7)) - 1,
                    Integer.parseInt(ds.substring(8, 10)), 0, 0, 0);
            d.set(Calendar.MILLISECOND, 0);
            d.add(Calendar.DAY_OF_YEAR, -(xqj - 1));  // 归到周一
            return d.getTimeInMillis();
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * 单周响应反推学期起始日：课程日期都在第 week 周内，
     * 起始日 = 该周周一 - (week-1)*7 天。无法推算返回 0。
     */
    private static long semStartFromWeek(JSONObject json, int week) {
        try {
            JSONArray list = json.getJSONArray("kbList");
            for (int i = 0; i < list.length(); i++) {
                long monday = mondayOfItem(list.getJSONObject(i));
                if (monday > 0) return monday - (week - 1) * 7L * 86400000L;
            }
        } catch (Exception ignored) {
        }
        return 0;
    }

    /**
     * 全学期(不带 zs)响应反推学期起始日：该响应里课程日期都落在"教务本周"，
     * 取课程数最多的周一为本周一；这些课程的 zcd 都包含本周周次 W，
     * 求交集唯一时 起始日 = 本周一 - (W-1)*7 天。交集不唯一返回 0。
     */
    private static long semStartFromAllWeeks(JSONObject json) {
        try {
            JSONArray list = json.getJSONArray("kbList");
            Map<Long, Integer> count = new HashMap<>();
            for (int i = 0; i < list.length(); i++) {
                long m = mondayOfItem(list.getJSONObject(i));
                if (m > 0) {
                    Integer c = count.get(m);
                    count.put(m, c == null ? 1 : c + 1);
                }
            }
            if (count.isEmpty()) return 0;
            long topMonday = 0;
            int top = -1;
            for (Map.Entry<Long, Integer> e : count.entrySet()) {
                if (e.getValue() > top) {
                    top = e.getValue();
                    topMonday = e.getKey();
                }
            }
            TreeSet<Integer> inter = null;
            for (int i = 0; i < list.length(); i++) {
                JSONObject k = list.getJSONObject(i);
                if (mondayOfItem(k) != topMonday) continue;
                TreeSet<Integer> ws = Ics.weeksOf(k.optString("zcd", ""));
                if (ws.isEmpty()) continue;
                if (inter == null) inter = ws;
                else inter.retainAll(ws);
                if (inter.size() <= 1) break;
            }
            if (inter == null || inter.size() != 1) return 0;
            return topMonday - (inter.first() - 1) * 7L * 86400000L;
        } catch (Exception e) {
            return 0;
        }
    }

    private ScheduleResult parse(JSONObject json) throws Exception {
        JSONArray list = json.getJSONArray("kbList");
        ScheduleResult res = new ScheduleResult();
        JSONObject xsxx = json.optJSONObject("xsxx");
        // 注意：optString 会把 JSON null 变成字符串 "null"，这里必须显式判空
        if (xsxx != null && !xsxx.isNull("XH")) res.xh = xsxx.optString("XH", "");
        for (int i = 0; i < list.length(); i++) {
            JSONObject k = list.getJSONObject(i);
            int[] se = parseJcor(k.optString("jcor", ""));
            int day = k.optInt("xqj", 0);
            if (day < 1 || day > 7 || se == null) continue;
            Course c = new Course();
            c.day = day;
            c.start = clampPeriod(se[0]);
            c.end = clampPeriod(se[1]);
            if (c.end < c.start) c.end = c.start;
            c.name = k.optString("kcmc", "");
            c.room = k.optString("cdmc", "").trim();
            c.campus = k.optString("xqmc", "");
            c.teacher = k.optString("xm", "");
            c.zcd = k.optString("zcd", "");
            c.xf = k.optString("xf", "");
            c.kclbmc = k.optString("kclbmc", "");
            c.jc = k.optString("jc", "");
            res.courses.add(c);
        }
        return res;
    }

    /** 序列化（本地缓存用） */
    public JSONObject toJson(ScheduleResult res) throws Exception {
        JSONObject o = new JSONObject();
        o.put("week", res.week);
        o.put("xh", res.xh);
        JSONArray a = new JSONArray();
        for (Course c : res.courses) {
            JSONObject k = new JSONObject();
            k.put("day", c.day);
            k.put("start", c.start);
            k.put("end", c.end);
            k.put("name", c.name);
            k.put("room", c.room);
            k.put("campus", c.campus);
            k.put("teacher", c.teacher);
            k.put("zcd", c.zcd);
            k.put("xf", c.xf);
            k.put("kclbmc", c.kclbmc);
            k.put("jc", c.jc);
            a.put(k);
        }
        o.put("courses", a);
        return o;
    }

    /** 反序列化（本地缓存用） */
    public static ScheduleResult fromJson(JSONObject o) throws Exception {
        ScheduleResult res = new ScheduleResult();
        res.week = o.getInt("week");
        res.xh = o.optString("xh", "");
        JSONArray a = o.getJSONArray("courses");
        for (int i = 0; i < a.length(); i++) {
            JSONObject k = a.getJSONObject(i);
            Course c = new Course();
            c.day = k.optInt("day", 1);
            if (c.day < 1 || c.day > 7) c.day = 1;
            c.start = clampPeriod(k.optInt("start", 1));
            c.end = clampPeriod(k.optInt("end", 1));
            if (c.end < c.start) c.end = c.start;
            c.name = k.optString("name");
            c.room = k.optString("room");
            c.campus = k.optString("campus");
            c.teacher = k.optString("teacher");
            c.zcd = k.optString("zcd");
            c.xf = k.optString("xf");
            c.kclbmc = k.optString("kclbmc");
            c.jc = k.optString("jc");
            res.courses.add(c);
        }
        return res;
    }

    /** 节次范围钳制到 1~N_PERIOD（防止教务异常数据/损坏缓存导致数组越界） */
    private static int clampPeriod(int p) {
        if (p < 1) return 1;
        return p > Reminders.N_PERIOD ? Reminders.N_PERIOD : p;
    }

    private static int[] parseJcor(String jcor) {
        try {
            String[] p = jcor.replace("节", "").split("-");
            int first = Integer.parseInt(p[0].trim());
            int last = p.length > 1 ? Integer.parseInt(p[1].trim()) : first;
            return new int[]{first, last};
        } catch (Exception e) {
            return null;
        }
    }

    /** 当前这轮扫码登录（用于取分享链接、二维码原图，以及重新出码时取消上一轮） */
    private volatile QrLogin qr;

    public void cancelQrLogin() {
        QrLogin q = qr;
        if (q != null) q.cancel();
    }

    /** 二维码对应的微信 OAuth 链接：可直接在企业微信里打开完成登录（同一台手机） */
    public String getQrShareUrl() {
        QrLogin q = qr;
        return q == null ? "" : q.getShareUrl();
    }

    public byte[] getQrPng() {
        QrLogin q = qr;
        return q == null ? null : q.getQrPng();
    }

    /** 登录后留下的统一认证会话（SSO_SESSION），用来下次静默续期，免重复扫码 */
    public Map<String, String> getCasCookies() {
        QrLogin q = qr;
        return q == null ? new HashMap<String, String>() : q.getCasCookies();
    }

    /**
     * 静默续期：用已保存的统一认证会话换一份新的教务会话（不扫码）。
     * 返回新的教务 cookie；CAS 会话也过期时抛异常，调用方回落扫码。
     */
    public Map<String, String> resumeSession(Map<String, String> casCookies) throws Exception {
        QrLogin q = new QrLogin(null);
        Map<String, String> cookies = q.resume(casCookies);
        qr = q;                      // 后续 getCasCookies 取刷新后的 SSO_SESSION
        setJwCookies(cookies);
        return cookies;
    }

    /**
     * 完整登录流程: 出企业微信二维码 -> 等手机扫码 -> 换教务会话 -> 拉课表。
     * 阻塞调用，必须在后台线程执行。
     */
    public void qrLogin() {
        status("正在获取登录二维码...");
        Map<String, String> cookies;
        try {
            QrLogin q = new QrLogin(new QrLogin.Callback() {
                @Override
                public void onQr(android.graphics.Bitmap bmp, String tip) {
                    if (cb != null) cb.onQrReady(bmp);
                }

                @Override
                public void onStatus(String msg) {
                    status(msg);
                }
            });
            qr = q;
            cookies = q.start(300);
        } catch (Exception e) {
            error(e.getMessage() == null ? "扫码登录失败" : e.getMessage());
            return;
        }
        setJwCookies(cookies);
        status("正在拉取课表...");
        try {
            cb.onSuccess(fetchTerm());
        } catch (Exception e) {
            error("课表获取失败，请重试");
        }
    }

    private void status(String msg) {
        if (cb != null) cb.onStatus(msg);
    }

    private void error(String msg) {
        if (cb != null) cb.onError(msg);
    }
}
