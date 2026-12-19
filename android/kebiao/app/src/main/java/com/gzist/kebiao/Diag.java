package com.gzist.kebiao;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** 登录诊断日志：内存环形缓冲，直接显示在登录页底部，方便截图定位 */
final class Diag {

    private static final int MAX = 200;
    private static final List<String> LINES = new ArrayList<>();
    private static Listener listener;

    interface Listener {
        void onLog(String all);
    }

    static void log(String msg) {
        String t = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        synchronized (LINES) {
            LINES.add(t + " " + msg);
            while (LINES.size() > MAX) LINES.remove(0);
        }
        Listener l = listener;
        if (l != null) l.onLog(dump());
    }

    static void clear() {
        synchronized (LINES) {
            LINES.clear();
        }
        Listener l = listener;
        if (l != null) l.onLog(dump());
    }

    static String dump() {
        synchronized (LINES) {
            StringBuilder sb = new StringBuilder();
            for (String s : LINES) sb.append(s).append('\n');
            return sb.toString();
        }
    }

    static void setListener(Listener l) {
        listener = l;
        if (l != null) l.onLog(dump());
    }

    /** 响应体截断，避免一坨 HTML 把界面刷满 */
    static String brief(String s) {
        return brief(s, 300);
    }

    static String brief(String s, int max) {
        if (s == null) return "";
        String t = s.replace("\n", " ").replace("\r", " ").trim();
        return t.length() > max ? t.substring(0, max) + "…" : t;
    }
}
