package com.gzist.kebiao;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ICS 日历 -> 课表课程（导入用）。
 *
 * 只做「通用解析」：一条 VEVENT = 一门课的一次课，
 * 由 DTSTART 得到星期与节次，由 RRULE 的 COUNT/UNTIL 得到周次范围。
 * 兼容系统日历、课程表 App、以及本 App 自己导出的 .ics。
 */
final class KbIcs {

    private KbIcs() {
    }

    private static final String[] WEEK_CN = {"日", "一", "二", "三", "四", "五", "六"};

    static List<KbEngine.Course> parse(String text) {
        List<KbEngine.Course> out = new ArrayList<>();
        if (text == null || !text.contains("BEGIN:VEVENT")) return out;

        // 折行还原：ICS 长行会以「空格/Tab」续行
        String flat = text.replace("\r\n", "\n").replace("\r", "\n")
                .replace("\n ", "").replace("\n\t", "");

        Map<String, String> ev = new LinkedHashMap<>();
        boolean in = false;
        for (String line : flat.split("\n")) {
            String s = line.trim();
            if (s.isEmpty()) continue;
            if (s.equalsIgnoreCase("BEGIN:VEVENT")) {
                in = true;
                ev.clear();
                continue;
            }
            if (s.equalsIgnoreCase("END:VEVENT")) {
                in = false;
                addCourse(out, ev);
                continue;
            }
            if (!in) continue;
            int colon = s.indexOf(':');
            if (colon <= 0) continue;
            String key = s.substring(0, colon);
            int semi = key.indexOf(';');
            if (semi > 0) key = key.substring(0, semi);     // 去掉 TZID 等参数
            ev.put(key.toUpperCase(), s.substring(colon + 1));
        }
        return dedupe(out);
    }

    private static void addCourse(List<KbEngine.Course> out, Map<String, String> ev) {
        String name = unescape(ev.get("SUMMARY"));
        String dtStart = ev.get("DTSTART");
        if (name.isEmpty() || dtStart == null) return;
        int[] st = toLocal(dtStart);
        if (st == null) return;
        int[] en = toLocal(ev.get("DTEND"));
        if (en == null) en = st;

        Calendar c = Calendar.getInstance();
        c.clear();
        c.set(st[0], st[1] - 1, st[2]);
        int dow = c.get(Calendar.DAY_OF_WEEK);            // 1=周日
        int day = dow == Calendar.SUNDAY ? 7 : dow - 1;   // 1=周一

        int start = periodOf(Reminders.PERIOD_START, st[3], st[4]);
        int end = Math.max(start, periodOf(Reminders.PERIOD_END, en[3], en[4]));

        int weeks = weeksOf(ev.get("RRULE"), st);
        if (weeks < 1) weeks = 1;
        if (weeks > 30) weeks = 30;

        KbEngine.Course k = new KbEngine.Course();
        k.name = name;
        k.day = day;
        k.start = start;
        k.end = end;
        k.jc = start + "-" + end + "节";
        k.zcd = "1-" + weeks + "周";
        k.room = unescape(ev.get("LOCATION"));
        k.teacher = teacherOf(ev.get("DESCRIPTION"));
        out.add(k);
    }

    /** 从 RRULE 取周数：COUNT=n 取 n；UNTIL=日期 按「起始日到截止日」折周；都没有按 18 周 */
    private static int weeksOf(String rrule, int[] st) {
        if (rrule == null || rrule.isEmpty()) return 18;
        String up = rrule.toUpperCase();
        Matcher mc = Pattern.compile("COUNT=(\\d{1,3})").matcher(up);
        if (mc.find()) {
            try {
                return Integer.parseInt(mc.group(1));
            } catch (Exception ignored) {
            }
        }
        Matcher mu = Pattern.compile("UNTIL=(\\d{8})").matcher(up);
        if (mu.find()) {
            try {
                Calendar a = Calendar.getInstance();
                a.clear();
                a.set(st[0], st[1] - 1, st[2]);
                Calendar b = Calendar.getInstance();
                b.clear();
                b.set(Integer.parseInt(mu.group(1).substring(0, 4)),
                        Integer.parseInt(mu.group(1).substring(4, 6)) - 1,
                        Integer.parseInt(mu.group(1).substring(6, 8)));
                long days = (b.getTimeInMillis() - a.getTimeInMillis()) / 86400000L;
                return (int) (days / 7) + 1;
            } catch (Exception ignored) {
            }
        }
        return 18;
    }

    /** 时间点 -> 节次：找最接近的作息时间（40 分钟以内），否则按「已开始的最后一节」估 */
    private static int periodOf(String[] times, int h, int mi) {
        int minutes = h * 60 + mi;
        int best = 0, bestDiff = Integer.MAX_VALUE;
        for (int p = 1; p < times.length; p++) {
            if (times[p] == null || times[p].isEmpty()) continue;
            int t = toMinutes(times[p]);
            int d = Math.abs(t - minutes);
            if (d < bestDiff) {
                bestDiff = d;
                best = p;
            }
        }
        if (bestDiff <= 40) return best;
        int guess = 1;
        for (int p = 1; p < times.length; p++) {
            if (times[p] == null || times[p].isEmpty()) continue;
            if (toMinutes(times[p]) <= minutes) guess = p;
        }
        return guess;
    }

    private static int toMinutes(String hhmm) {
        try {
            int i = hhmm.indexOf(':');
            return Integer.parseInt(hhmm.substring(0, i)) * 60 + Integer.parseInt(hhmm.substring(i + 1));
        } catch (Exception e) {
            return 0;
        }
    }

    /** 解析 yyyyMMdd'T'HHmmss[Z] / yyyyMMdd -> {年,月,日,时,分}（本地时间） */
    private static int[] toLocal(String v) {
        if (v == null) return null;
        String s = v.trim();
        boolean utc = s.endsWith("Z");
        if (utc) s = s.substring(0, s.length() - 1);
        try {
            int y = Integer.parseInt(s.substring(0, 4));
            int mo = Integer.parseInt(s.substring(4, 6));
            int d = Integer.parseInt(s.substring(6, 8));
            int h = 0, mi = 0;
            if (s.length() >= 13) {
                h = Integer.parseInt(s.substring(9, 11));
                mi = Integer.parseInt(s.substring(11, 13));
            }
            if (utc) {
                Calendar u = Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"));
                u.clear();
                u.set(y, mo - 1, d, h, mi);
                Calendar l = Calendar.getInstance();
                l.setTimeInMillis(u.getTimeInMillis());
                return new int[]{l.get(Calendar.YEAR), l.get(Calendar.MONTH) + 1,
                        l.get(Calendar.DAY_OF_MONTH), l.get(Calendar.HOUR_OF_DAY), l.get(Calendar.MINUTE)};
            }
            return new int[]{y, mo, d, h, mi};
        } catch (Exception e) {
            return null;
        }
    }

    private static String teacherOf(String desc) {
        if (desc == null) return "";
        // 先按 ICS 的转义换行切段，避免「教师: 张三\n节次: 1-2节」把节次也算进教师名
        for (String part : desc.replace("\r", "\n").split("\\\\n|\\\\N|\n")) {
            String s = unescape(part).trim();
            if (s.isEmpty()) continue;
            Matcher m = Pattern.compile("教\\s*师\\s*[:：]\\s*(.+)").matcher(s);
            if (m.find()) return m.group(1).trim();
        }
        return "";
    }

    private static String unescape(String v) {
        if (v == null) return "";
        return v.replace("\\n", " ").replace("\\N", " ").replace("\\,", ",")
                .replace("\\;", ";").replace("\\\\", "\\").trim();
    }

    /** 同一门课常有多个 VEVENT，按「名称+星期+节次+教室+周次」去重 */
    private static List<KbEngine.Course> dedupe(List<KbEngine.Course> list) {
        Map<String, KbEngine.Course> m = new LinkedHashMap<>();
        for (KbEngine.Course c : list) {
            String key = c.name + "|" + c.day + "|" + c.start + "|" + c.end + "|" + c.room + "|" + c.zcd;
            if (!m.containsKey(key)) m.put(key, c);
        }
        return new ArrayList<>(m.values());
    }
}
