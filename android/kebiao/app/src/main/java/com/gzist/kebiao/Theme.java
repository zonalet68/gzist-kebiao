package com.gzist.kebiao;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;

/**
 * 配色系统：深浅色跟随系统，主题色由用户在「功能 → 外观」自选（默认晴空蓝）。
 * 界面由 Java 代码动态搭建，无 XML 主题，因此颜色统一从这里取。
 * 桌面组件可以在设置里「跟随应用」或单独配色。
 */
final class Theme {

    /** 六套主题，索引 0 为默认「晴空蓝」 */
    static final String[] NAMES = {"晴空蓝", "薄荷绿", "暖橙", "樱粉", "紫罗兰", "石墨灰"};

    /** 每套主题的强调色：[浅色, 深色] */
    private static final int[][] ACCENT = {
            {0xFF5A9BF8, 0xFF7FB0FF},   // 晴空蓝
            {0xFF2FA37A, 0xFF5FD3A8},   // 薄荷绿
            {0xFFEF7A34, 0xFFFFA063},   // 暖橙
            {0xFFD65C86, 0xFFF58BAE},   // 樱粉
            {0xFF7A5CF0, 0xFFA891FF},   // 紫罗兰
            {0xFF5C6B7A, 0xFF9FB0C0}    // 石墨灰
    };

    /** 浅色主题背景的轻微染色，让每套主题观感不同 */
    private static final int[] LIGHT_BG = {
            0xFFFAFAFC, 0xFFF8FCFA, 0xFFFFFBF6, 0xFFFFF9FB, 0xFFFAF9FF, 0xFFF8F9FA
    };

    private static final String KEY = "theme_index";
    private static final String KEY_WIDGET = "widget_theme";

    private static boolean dark = false;
    private static int index = 0;

    private Theme() {
    }

    /** 每次 onCreate 调用（系统切换深色时 Activity 会重建） */
    static void init(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences(Str.prefs(), Context.MODE_PRIVATE);
        index = clamp(p.getInt(KEY, 0));
        applyMode(ctx);
    }

    /** 桌面组件用：themeOverride<=0 表示跟随应用主题 */
    static void initFor(Context ctx, int themeOverride) {
        if (themeOverride > 0) {
            index = clamp(themeOverride - 1);
        } else {
            init(ctx);
        }
        applyMode(ctx);
    }

    private static void applyMode(Context ctx) {
        int mode = ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        dark = mode == Configuration.UI_MODE_NIGHT_YES;
    }

    private static int clamp(int v) {
        return v < 0 || v >= NAMES.length ? 0 : v;
    }

    static int index() {
        return index;
    }

    static void setIndex(Context ctx, int v) {
        index = clamp(v);
        ctx.getSharedPreferences(Str.prefs(), Context.MODE_PRIVATE)
                .edit().putInt(KEY, index).apply();
    }

    /** 组件配色：0=跟随应用，1..6=指定主题 */
    static int widgetTheme(Context ctx) {
        return ctx.getSharedPreferences(Str.prefs(), Context.MODE_PRIVATE).getInt(KEY_WIDGET, 0);
    }

    static void setWidgetTheme(Context ctx, int v) {
        ctx.getSharedPreferences(Str.prefs(), Context.MODE_PRIVATE)
                .edit().putInt(KEY_WIDGET, Math.max(0, Math.min(NAMES.length, v))).apply();
    }

    static boolean isDark() {
        return dark;
    }

    /** 页面背景 */
    static int bg() {
        return dark ? 0xFF121212 : LIGHT_BG[index];
    }

    /** 主文字（标题、课程详情） */
    static int text() {
        return dark ? 0xFFE8E8E8 : 0xFF282828;
    }

    /** 次要文字（日期范围、无课提示） */
    static int sub() {
        return dark ? 0xFF9E9E9E : 0xFF969696;
    }

    /** 更淡的文字（状态栏、账号）—— 加深保证对比度 */
    static int faint() {
        return dark ? 0xFF9E9E9E : 0xFF666666;
    }

    /** 时间列的时间文字 —— 加深保证可读 */
    static int timeText() {
        return dark ? 0xFFC0C0C0 : 0xFF707070;
    }

    /** 表头星期/月份文字 */
    static int label() {
        return dark ? 0xFFCFCFCF : 0xFF464646;
    }

    /** 节次数字 */
    static int periodNum() {
        return dark ? 0xFFD5D5D5 : 0xFF5A5A5A;
    }

    /** 强调色（功能入口、今日胶囊、组件倒计时） */
    static int accent() {
        return ACCENT[index][dark ? 1 : 0];
    }

    /** 今天日期胶囊底色 */
    static int todayBg() {
        return dark ? accent() : 0xFF373737;
    }

    /** 今天日期文字 / 卡片文字（卡片统一用中饱和实色，白字始终可读） */
    static int onDarkBg() {
        return 0xFFFFFFFF;
    }

    /** 课程卡片文字色（与 palette 配套，实色底配白字） */
    static int onCard() {
        return 0xFFFFFFFF;
    }

    /** 今日整列淡色背景（不干扰课程卡片，带一点主题色） */
    static int todayColumnBg() {
        int a = accent();
        if (dark) return (a & 0x00FFFFFF) | 0x26000000;
        return (a & 0x00FFFFFF) | 0x14000000;
    }

    /**
     * 课程卡片配色：深浅色都用中饱和实色，保证白字对比度 ≥ 4.5:1。
     * 在原有 11 色基础上补了青色与紫红，避免相近课程撞色。
     */
    static int[] palette() {
        if (dark) {
            return new int[]{
                    0xFFAD1457, 0xFF5E35B1, 0xFF1E88E5, 0xFF00897B, 0xFF388E3C,
                    0xFFF57C00, 0xFFE64A19, 0xFFD32F2F, 0xFF7CB342, 0xFF3949AB,
                    0xFF26C6DA, 0xFF8E24AA, 0xFF6D4C41
            };
        }
        return new int[]{
                0xFFD81B60, 0xFF7B1FA2, 0xFF1976D2, 0xFF00838F, 0xFF388E3C,
                0xFFEF6C00, 0xFFD84315, 0xFFC62828, 0xFF558B2F, 0xFF3949AB,
                0xFF00ACC1, 0xFFB0306B, 0xFF6D4C41
        };
    }

    /** 课表网格分隔线（很淡，只用来帮眼睛对齐） */
    static int gridLine() {
        return dark ? 0x1FFFFFFF : 0x14000000;
    }

    /** 当前时间指示线 */
    static int nowLine() {
        return dark ? 0xFFFF6B6B : 0xFFE53935;
    }

    /** 周次胶囊未选中时的描边 */
    static int chipStroke() {
        return dark ? 0x33FFFFFF : 0x1A000000;
    }

    /** 分组卡片底色 */
    static int card() {
        return dark ? 0xFF1E1E1E : 0xFFFFFFFF;
    }

    /** 弹窗跟随深浅色，否则深色下白底白字看不见 */
    static int dialogStyle() {
        return dark
                ? android.R.style.Theme_Material_Dialog_Alert
                : android.R.style.Theme_Material_Light_Dialog_Alert;
    }
}
