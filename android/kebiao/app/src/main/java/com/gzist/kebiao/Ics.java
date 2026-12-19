package com.gzist.kebiao;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.TreeSet;

/**
 * 整学期课表 -> ICS 日历文本（纯本地生成，不含学号等个人信息）
 * 按周次展开事件: 连周课程用 RRULE，单双周用 INTERVAL=2
 */
final class Ics {

    private static final int FOLD_BYTES = 72;

    private Ics() {
    }

    /**
     * @param courses 整学期课程
     * @param pStart  各节次开始时间（下标=节次）
     * @param pEnd    各节次结束时间
     * @param sy/sm/sd 学期起始周的周一（年/月/日）
     */
    static String build(List<KbEngine.Course> courses, String[] pStart, String[] pEnd,
                        int sy, int sm, int sd) {
        StringBuilder sb = new StringBuilder(32 * 1024);
        sb.append("BEGIN:VCALENDAR\r\n");
        sb.append("VERSION:2.0\r\n");
        sb.append("PRODID:-//GZIST Kebiao//CN\r\n");
        sb.append("CALSCALE:GREGORIAN\r\n");
        sb.append("METHOD:PUBLISH\r\n");
        sb.append(fold("X-WR-CALNAME", "我的课表")).append("\r\n");
        sb.append("X-WR-TIMEZONE:Asia/Shanghai\r\n");
        sb.append("BEGIN:VTIMEZONE\r\n");
        sb.append("TZID:Asia/Shanghai\r\n");
        sb.append("BEGIN:STANDARD\r\n");
        sb.append("DTSTART:19700101T000000\r\n");
        sb.append("TZOFFSETFROM:+0800\r\n");
        sb.append("TZOFFSETTO:+0800\r\n");
        sb.append("TZNAME:CST\r\n");
        sb.append("END:STANDARD\r\n");
        sb.append("END:VTIMEZONE\r\n");

        Calendar base = Calendar.getInstance();
        base.clear();
        base.set(sy, sm - 1, sd, 0, 0, 0);
        String stamp = utc(System.currentTimeMillis());

        int seq = 0;
        for (KbEngine.Course c : courses) {
            if (c == null || c.day < 1 || c.day > 7) continue;
            if (c.start < 1 || c.end < 1) continue;
            if (c.start >= pStart.length || c.end >= pEnd.length) continue;
            if (empty(pStart[c.start]) || empty(pEnd[c.end])) continue;

            TreeSet<Integer> weeks = weeksOf(c.zcd);
            if (weeks.isEmpty()) continue;

            String startTime = hm(pStart[c.start]) + "00";
            String endTime = hm(pEnd[c.end]) + "00";
            String summary = c.name.isEmpty() ? "课程" : c.name;
            String location = join(c.campus, c.room);
            StringBuilder desc = new StringBuilder();
            if (!c.teacher.isEmpty()) desc.append("教师: ").append(c.teacher).append("\n");
            desc.append("节次: ").append(c.jc.isEmpty() ? (c.start + "-" + c.end + "节") : c.jc);

            for (int[] run : runsOf(weeks)) {
                int week = run[0];
                int step = run[1];
                int count = run[2];
                Calendar d = (Calendar) base.clone();
                d.add(Calendar.DAY_OF_MONTH, (week - 1) * 7 + (c.day - 1));
                String date = new SimpleDateFormat("yyyyMMdd", Locale.US).format(d.getTime());
                seq++;

                sb.append("BEGIN:VEVENT\r\n");
                sb.append("UID:").append(seq).append('-').append(Integer.toHexString(hash(c)))
                        .append("@gzist.kebiao\r\n");
                sb.append("DTSTAMP:").append(stamp).append("\r\n");
                sb.append("DTSTART;TZID=Asia/Shanghai:").append(date).append('T')
                        .append(startTime).append("\r\n");
                sb.append("DTEND;TZID=Asia/Shanghai:").append(date).append('T')
                        .append(endTime).append("\r\n");
                if (count > 1) {
                    sb.append("RRULE:FREQ=WEEKLY;INTERVAL=").append(step)
                            .append(";COUNT=").append(count).append("\r\n");
                }
                sb.append(fold("SUMMARY", summary)).append("\r\n");
                if (!location.isEmpty()) {
                    sb.append(fold("LOCATION", location)).append("\r\n");
                }
                sb.append(fold("DESCRIPTION", desc.toString())).append("\r\n");
                // 日历自身也提前 20 分钟提醒（与 App 内提醒一致）
                sb.append("BEGIN:VALARM\r\n");
                sb.append("TRIGGER:-PT20M\r\n");
                sb.append("ACTION:DISPLAY\r\n");
                sb.append(fold("DESCRIPTION", summary)).append("\r\n");
                sb.append("END:VALARM\r\n");
                sb.append("END:VEVENT\r\n");
            }
        }
        sb.append("END:VCALENDAR\r\n");
        return sb.toString();
    }

    /** zcd -> 周次集合，如 "1-16周(单)" -> 1,3,5...15 */
    /** 与课表网格共用一套周次解析（含官方模板的「1-5、7-11单、12-16双」），避免日历与课表不一致 */
    static TreeSet<Integer> weeksOf(String zcd) {
        return KbEngine.weeksOf(zcd);
    }

    /** 把有序周次切成等差段: {起始周, 间隔, 次数} */
    private static List<int[]> runsOf(TreeSet<Integer> weeks) {
        List<Integer> ws = new ArrayList<>(weeks);
        List<int[]> runs = new ArrayList<>();
        int i = 0;
        while (i < ws.size()) {
            int step = 1;
            if (i + 1 < ws.size()) step = ws.get(i + 1) - ws.get(i);
            // 只把"逐周(1)"和"单双周(2)"视作等差段, 其他间隔(如 3周 + 6-8周)分开成独立事件
            if (step != 1 && step != 2) step = 1;
            int count = 1;
            int j = i + 1;
            while (j < ws.size() && ws.get(j) - ws.get(j - 1) == step) {
                count++;
                j++;
            }
            runs.add(new int[]{ws.get(i), step, count});
            i = j;
        }
        return runs;
    }

    private static String hm(String t) {
        int p = t.indexOf(':');
        if (p < 0) return "0000";
        String h = t.substring(0, p).trim();
        String m = t.substring(p + 1).trim();
        while (h.length() < 2) h = "0" + h;
        while (m.length() < 2) m = "0" + m;
        return h + m;
    }

    private static String utc(long ms) {
        SimpleDateFormat f = new SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f.format(new Date(ms));
    }

    private static boolean empty(String s) {
        return s == null || s.isEmpty();
    }

    private static String join(String a, String b) {
        if (empty(a)) return empty(b) ? "" : b;
        if (empty(b)) return a;
        return a + " " + b;
    }

    private static int hash(KbEngine.Course c) {
        String k = c.name + "|" + c.room + "|" + c.day + "|" + c.start + "|" + c.zcd;
        int h = 17;
        for (int i = 0; i < k.length(); i++) h = h * 31 + k.charAt(i);
        return h;
    }

    /** 转义 + 按 RFC5545 折行（UTF-8 字节数，中文最多 24 字/行） */
    private static String fold(String prop, String value) {
        String v = escape(value == null ? "" : value);
        StringBuilder out = new StringBuilder();
        out.append(prop).append(':');
        int bytes = prop.length() + 1;
        int limit = FOLD_BYTES;
        for (int i = 0; i < v.length(); i++) {
            char ch = v.charAt(i);
            int b = utf8Len(ch);
            if (bytes + b > limit) {
                out.append("\r\n ");
                bytes = 1;
            }
            out.append(ch);
            bytes += b;
        }
        return out.toString();
    }

    private static int utf8Len(char ch) {
        if (ch < 0x80) return 1;
        if (ch < 0x800) return 2;
        return 3;
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\")
                .replace(";", "\\;")
                .replace(",", "\\,")
                .replace("\r\n", "\\n")
                .replace("\n", "\\n")
                .replace("\r", "\\n");
    }
}
