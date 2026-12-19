package com.gzist.kebiao;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * 纯本地扩展能力（不联网、不含学号）：
 * 1) 某周课表 -> 短口令（JSON + deflate + Base64）
 * 2) 整学期课程 -> 频次统计文本
 * 3) 整学期课程 -> 30周 × 7天 节次热度
 */
final class KbExtra {

    private static final String CODE_PREFIX = "KB2.";
    private static final int MAX_WEEK = 30;
    private static final String[] DAY = {"", "一", "二", "三", "四", "五", "六", "日"};

    private KbExtra() {
    }

    // ==================== 口令 ====================

    static class Result {
        int week;
        List<KbEngine.Course> courses = new ArrayList<>();
    }

    /** 把某周课表压成口令；失败返回空串 */
    static String encode(int week, List<KbEngine.Course> courses) {
        try {
            JSONArray arr = new JSONArray();
            for (KbEngine.Course c : courses) {
                if (c == null || c.day < 1 || c.day > 7) continue;
                if (c.start < 1 || c.end < c.start) continue;
                JSONArray o = new JSONArray();
                o.put(c.day);
                o.put(c.start);
                o.put(c.end);
                o.put(c.name);
                o.put(c.room);
                arr.put(o);
            }
            if (arr.length() == 0) return "";
            JSONObject root = new JSONObject();
            root.put("w", week);
            root.put("c", arr);
            byte[] comp = deflate(root.toString().getBytes("UTF-8"));
            return CODE_PREFIX + Base64.encodeToString(comp,
                    Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        } catch (Exception e) {
            return "";
        }
    }

    /** 解析口令；无效返回 null */
    static Result decode(String input) {
        if (input == null) return null;
        String s = input.replaceAll("\\s+", "");
        // 容忍被聊天软件加上的前后缀
        int i = s.indexOf(CODE_PREFIX);
        if (i < 0) return null;
        // 只保留 Base64 字符，避免粘贴时带的标点/表情影响解码
        StringBuilder b = new StringBuilder();
        for (char ch : s.substring(i + CODE_PREFIX.length()).toCharArray()) {
            if ((ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z')
                    || (ch >= '0' && ch <= '9')
                    || ch == '-' || ch == '_' || ch == '+' || ch == '/') {
                b.append(ch);
            }
        }
        s = b.toString();
        JSONObject root = null;
        try {
            root = new JSONObject(inflate(Base64.decode(s,
                    Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING)));
        } catch (Exception e1) {
            try {
                root = new JSONObject(inflate(Base64.decode(s, Base64.DEFAULT)));
            } catch (Exception e2) {
                return null;
            }
        }
        try {
            Result r = new Result();
            r.week = root.optInt("w", 0);
            if (r.week < 1 || r.week > MAX_WEEK) return null;
            JSONArray arr = root.optJSONArray("c");
            if (arr == null || arr.length() == 0) return null;
            for (int k = 0; k < arr.length(); k++) {
                JSONArray o = arr.optJSONArray(k);
                if (o == null || o.length() < 5) continue;
                int day = o.optInt(0, 0);
                int start = o.optInt(1, 0);
                int end = o.optInt(2, 0);
                if (day < 1 || day > 7 || start < 1 || start > 10 || end < start || end > 10) continue;
                KbEngine.Course c = new KbEngine.Course();
                c.day = day;
                c.start = start;
                c.end = end;
                c.name = o.optString(3, "");
                c.room = o.optString(4, "");
                r.courses.add(c);
            }
            return r.courses.isEmpty() ? null : r;
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] deflate(byte[] raw) {
        Deflater d = new Deflater(Deflater.BEST_COMPRESSION);
        d.setInput(raw);
        d.finish();
        ByteArrayOutputStream bos = new ByteArrayOutputStream(raw.length / 2 + 64);
        byte[] buf = new byte[4096];
        while (!d.finished()) {
            int n = d.deflate(buf);
            if (n <= 0) break;
            bos.write(buf, 0, n);
        }
        d.end();
        return bos.toByteArray();
    }

    private static String inflate(byte[] comp) throws Exception {
        Inflater inf = new Inflater();
        inf.setInput(comp);
        ByteArrayOutputStream bos = new ByteArrayOutputStream(comp.length * 3 + 64);
        byte[] buf = new byte[4096];
        int total = 0;
        final int MAX_BYTES = 1024 * 1024;   // 口令解压上限，防「解压炸弹」OOM
        try {
            while (!inf.finished()) {
                int n = inf.inflate(buf);
                if (n <= 0) break;
                total += n;
                if (total > MAX_BYTES) throw new IOException("课表口令内容过大");
                bos.write(buf, 0, n);
            }
        } finally {
            inf.end();
        }
        return new String(bos.toByteArray(), "UTF-8");
    }

    // ==================== 槽位展开（统计 / 热力图 / 曲线共用口径） ====================

    /**
     * 整学期课程展开为占用槽位集合：slot = 周*128 + 星期*16 + 节次。
     * 不采用教务任何"学时"字段；同一门课在同一 周×日×节 的重复条目自动去重，
     * 从根源上避免"周学时"虚高、"周学时×跨周≠学期节数"的口径打架。
     */
    private static TreeSet<Integer> unionSlots(List<KbEngine.Course> courses) {
        TreeSet<Integer> all = new TreeSet<>();
        for (TreeSet<Integer> s : slotsByCourse(courses).values()) all.addAll(s);
        return all;
    }

    /** 按课程名分组的槽位集合（LinkedHashMap 保持出现顺序） */
    private static Map<String, TreeSet<Integer>> slotsByCourse(List<KbEngine.Course> courses) {
        Map<String, TreeSet<Integer>> m = new LinkedHashMap<>();
        if (courses == null) return m;
        for (KbEngine.Course c : courses) {
            if (c == null || c.day < 1 || c.day > 7) continue;
            if (c.start < 1 || c.end < c.start) continue;
            TreeSet<Integer> ws = Ics.weeksOf(c.zcd);
            if (ws.isEmpty()) continue;
            String name = c.name.isEmpty() ? "未命名课程" : c.name;
            TreeSet<Integer> set = m.get(name);
            if (set == null) {
                set = new TreeSet<>();
                m.put(name, set);
            }
            int end = Math.min(c.end, 10);
            for (int w : ws) {
                if (w < 1 || w > MAX_WEEK) continue;
                for (int p = c.start; p <= end; p++) {
                    set.add(w * 128 + c.day * 16 + p);
                }
            }
        }
        return m;
    }

    // ==================== 频率统计 ====================

    /** 学期总节数 / 最忙周 / 有课周平均，以及每天课时（整学期累计），全部按槽位去重口径 */
    static String statsText(List<KbEngine.Course> courses) {
        Map<String, TreeSet<Integer>> by = slotsByCourse(courses);
        if (by.isEmpty()) return "暂无课程数据";

        TreeSet<Integer> all = new TreeSet<>();
        for (TreeSet<Integer> s : by.values()) all.addAll(s);
        int total = all.size();
        int[] perWeek = new int[MAX_WEEK + 1];
        int[] perDay = new int[8];
        for (int slot : all) {
            perWeek[slot / 128]++;
            perDay[(slot % 128) / 16]++;
        }
        int busyMax = 0, busyWeek = 0, activeWeeks = 0;
        for (int w = 1; w <= MAX_WEEK; w++) {
            if (perWeek[w] > 0) activeWeeks++;
            if (perWeek[w] > busyMax) {
                busyMax = perWeek[w];
                busyWeek = w;
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append("课程 ").append(by.size()).append(" 门 · 学期共 ").append(total).append(" 节\n");
        sb.append("最忙第 ").append(busyWeek).append(" 周 ").append(busyMax)
                .append(" 节 · 有课周平均 ").append(String.format(Locale.US, "%.1f",
                        activeWeeks > 0 ? (double) total / activeWeeks : 0)).append(" 节\n");
        sb.append(String.format(Locale.US, "按每节 45 分钟估算，学期约 %.1f 小时\n", total * 45 / 60.0));
        sb.append("\n◆ 每门课程\n");
        List<Map.Entry<String, TreeSet<Integer>>> entries = new ArrayList<>(by.entrySet());
        Collections.sort(entries, (a, b) -> b.getValue().size() - a.getValue().size());
        for (Map.Entry<String, TreeSet<Integer>> e : entries) {
            TreeSet<Integer> s = e.getValue();
            TreeSet<Integer> weeks = new TreeSet<>();
            for (int slot : s) weeks.add(slot / 128);
            int k = weeks.size();
            sb.append(e.getKey()).append('\n');
            sb.append("    学期 ").append(s.size()).append(" 节 · 跨 ").append(k)
                    .append(" 周 · 周均 ").append(String.format(Locale.US, "%.1f",
                            k > 0 ? (double) s.size() / k : 0)).append(" 节\n");
        }
        sb.append("\n◆ 每天课时（整学期累计）\n");
        for (int d = 1; d <= 7; d++) {
            sb.append("周").append(DAY[d]).append(' ').append(perDay[d]).append(" 节");
            if (d < 7) sb.append(" · ");
        }
        return sb.toString();
    }

    // ==================== 学期热力图 ====================

    /** [周次1..30][星期1..7] = 该天占用节数（槽位去重口径，0~10 左右） */
    static int[][] heat(List<KbEngine.Course> courses) {
        int[][] g = new int[MAX_WEEK + 1][8];
        for (int slot : unionSlots(courses)) {
            g[slot / 128][(slot % 128) / 16]++;
        }
        return g;
    }
}
