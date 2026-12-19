package com.gzist.kebiao;

import java.util.ArrayList;
import java.util.List;

/**
 * 课表 CSV 互通：导出成通用表头（WakeUp / Excel / WPS 都能识别），
 * 导入时按表头别名宽容匹配，不依赖列顺序。
 */
final class KbCsv {

    static final String HEADER = "课程名称,星期,开始节次,结束节次,周次,地点,教师,学分";

    static final String[] HEADER_CELLS =
            {"课程名称", "星期", "开始节次", "结束节次", "周次", "地点", "教师", "学分"};

    /** 导出成「行数组」：CSV 与 xlsx 共用一份表头，避免两处写歪 */
    static List<List<String>> exportRows(List<KbEngine.Course> courses) {
        List<List<String>> rows = new ArrayList<>();
        List<String> head = new ArrayList<>();
        for (String h : HEADER_CELLS) head.add(h);
        rows.add(head);
        for (KbEngine.Course c : courses) {
            List<String> r = new ArrayList<>();
            r.add(c.name == null ? "" : c.name);
            r.add(String.valueOf(c.day));
            r.add(String.valueOf(c.start));
            r.add(String.valueOf(c.end));
            r.add(clean(weeksOf(c)));
            r.add(c.room == null ? "" : c.room);
            r.add(c.teacher == null ? "" : c.teacher);
            r.add(c.xf == null ? "" : c.xf);
            rows.add(r);
        }
        return rows;
    }

    private static String clean(String s) {
        return s == null ? "" : s.replace("\r", " ").replace("\n", " ").trim();
    }

    /** 一节课导出为一行；星期 1~7 表示周一~周日 */
    static String export(List<KbEngine.Course> courses) {
        StringBuilder sb = new StringBuilder();
        for (List<String> row : exportRows(courses)) {
            for (int i = 0; i < row.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append(q(row.get(i)));
            }
            sb.append("\r\n");
        }
        return sb.toString();
    }

    /** zcd 可能形如「1-16周」，导出时统一去掉「周」字，数字范围更好认 */
    private static String weeksOf(KbEngine.Course c) {
        String s = c.zcd == null ? "" : c.zcd.trim();
        return s.replace("周", "").replace("（", "").replace("）", "");
    }

    private static String q(String s) {
        if (s == null) return "";
        String v = s.replace("\r", " ").replace("\n", " ").trim();
        if (v.contains(",") || v.contains("\"")) {
            v = "\"" + v.replace("\"", "\"\"") + "\"";
        }
        return v;
    }

    // ==================== 导入 ====================

    private enum Col {NAME, DAY, START, END, PERIOD, WEEKS, ROOM, TEACHER, CREDIT, UNKNOWN}

    /** 解析 CSV / TSV 文本；失败行直接跳过，不影响其它课程 */
    static List<KbEngine.Course> parse(String text) {
        if (text == null) return new ArrayList<>();
        if (text.startsWith("\uFEFF")) text = text.substring(1);   // 去掉 Excel 的 BOM
        return parseRows(splitCsv(text));
    }

    /** 行数组 → 课程（CSV 与 xlsx 共用同一套表头识别逻辑） */
    static List<KbEngine.Course> parseRows(List<List<String>> rows) {
        List<KbEngine.Course> out = new ArrayList<>();
        if (rows == null || rows.isEmpty()) return out;

        // 找表头行：前 5 行里第一行能识别出「课程名」的
        int headerRow = -1;
        Col[] cols = null;
        for (int i = 0; i < Math.min(5, rows.size()); i++) {
            Col[] c = mapHeader(rows.get(i));
            int hit = 0;
            for (Col x : c) if (x != Col.UNKNOWN) hit++;
            if (hit >= 2) {
                headerRow = i;
                cols = c;
                break;
            }
        }
        if (cols == null) return out;   // 认不出表头就不猜，交给上层提示

        for (int i = headerRow + 1; i < rows.size(); i++) {
            List<String> r = rows.get(i);
            if (r.isEmpty()) continue;
            KbEngine.Course c = new KbEngine.Course();
            try {
                for (int k = 0; k < cols.length && k < r.size(); k++) {
                    String v = r.get(k).trim();
                    switch (cols[k]) {
                        case NAME: c.name = v; break;
                        case DAY: c.day = dayOf(v); break;
                        case START: c.start = num(v); break;
                        case END: c.end = num(v); break;
                        case PERIOD: {
                            int[] se = periodOf(v);
                            c.start = se[0];
                            c.end = se[1];
                            break;
                        }
                        case WEEKS: c.zcd = v; break;
                        case ROOM: c.room = v; break;
                        case TEACHER: c.teacher = v; break;
                        case CREDIT: c.xf = v; break;
                        default: break;
                    }
                }
            } catch (Exception ignored) {
                continue;
            }
            if (c.name == null || c.name.trim().isEmpty()) continue;
            if (c.day < 1 || c.day > 7) continue;
            if (c.start <= 0) continue;
            if (c.end < c.start) c.end = c.start;
            if (c.end > 20) c.end = 20;
            if (c.zcd == null || c.zcd.isEmpty()) c.zcd = "1-30周";
            if (!c.zcd.contains("周")) c.zcd = c.zcd + "周";
            c.jc = c.start + "-" + c.end + "节";
            out.add(c);
        }
        return out;
    }

    private static Col[] mapHeader(List<String> row) {
        Col[] cols = new Col[row.size()];
        for (int i = 0; i < row.size(); i++) cols[i] = classify(row.get(i));
        return cols;
    }

    private static Col classify(String raw) {
        String h = raw == null ? "" : raw.trim().toLowerCase()
                .replace(" ", "").replace("_", "").replace("-", "");
        if (h.isEmpty()) return Col.UNKNOWN;
        if (h.contains("课程名") || h.equals("课程") || h.equals("名称")
                || h.equals("name") || h.equals("course") || h.contains("课程名称")) return Col.NAME;
        if (h.contains("星期") || h.contains("周几") || h.equals("day") || h.equals("weekday")) return Col.DAY;
        if (h.contains("开始节") || h.contains("起始节") || h.equals("start")) return Col.START;
        if (h.contains("结束节") || h.contains("终止节") || h.equals("end")) return Col.END;
        if (h.equals("节次") || h.equals("节数") || h.equals("节") || h.contains("上课节次")) return Col.PERIOD;
        if (h.contains("周次") || h.contains("周数") || h.equals("weeks") || h.equals("week")) return Col.WEEKS;
        if (h.contains("地点") || h.contains("教室") || h.contains("上课地点")
                || h.equals("room") || h.equals("location")) return Col.ROOM;
        if (h.contains("教师") || h.contains("老师") || h.contains("任课")
                || h.equals("teacher")) return Col.TEACHER;
        if (h.contains("学分") || h.equals("credit")) return Col.CREDIT;
        return Col.UNKNOWN;
    }

    private static int dayOf(String v) {
        String s = v.trim().toLowerCase();
        String[] cn = {"一", "二", "三", "四", "五", "六", "日"};
        for (int i = 0; i < cn.length; i++) {
            if (s.contains("周" + cn[i]) || s.equals(cn[i]) || s.contains("星期" + cn[i])) return i + 1;
        }
        if (s.contains("周天") || s.contains("星期天")) return 7;
        String d = s.replaceAll("[^0-9]", "");
        if (!d.isEmpty()) {
            int n = Integer.parseInt(d);
            return n == 0 ? 7 : Math.min(7, n);
        }
        return 0;
    }

    private static int num(String v) {
        String d = v.replaceAll("[^0-9]", "");
        return d.isEmpty() ? 0 : Integer.parseInt(d);
    }

    /** 「3-4节」「3~4」「第3-4节」都解析成 {3,4}；单个数字则首尾相同 */
    private static int[] periodOf(String v) {
        String s = v.replace("第", "").replace("节", "").replace("~", "-")
                .replace("—", "-").replace("－", "-");
        String[] parts = s.split("-");
        int a = num(parts[0]);
        int b = parts.length > 1 ? num(parts[1]) : a;
        if (b < a) b = a;
        return new int[]{a, b};
    }

    /** 极简 CSV 解析：支持引号、转义引号、\r\n 与 \n，也兼容 TSV */
    private static List<List<String>> splitCsv(String text) {
        char delim = text.indexOf('\t') > 0 && text.indexOf(',') < 0 ? '\t' : ',';
        List<List<String>> rows = new ArrayList<>();
        List<String> cur = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (quoted) {
                if (ch == '"') {
                    if (i + 1 < text.length() && text.charAt(i + 1) == '"') {
                        cell.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    cell.append(ch);
                }
            } else if (ch == '"') {
                quoted = true;
            } else if (ch == delim) {
                cur.add(cell.toString());
                cell.setLength(0);
            } else if (ch == '\n') {
                cur.add(cell.toString());
                cell.setLength(0);
                rows.add(cur);
                cur = new ArrayList<>();
            } else if (ch != '\r') {
                cell.append(ch);
            }
        }
        if (cell.length() > 0 || !cur.isEmpty()) {
            cur.add(cell.toString());
            rows.add(cur);
        }
        return rows;
    }
}
