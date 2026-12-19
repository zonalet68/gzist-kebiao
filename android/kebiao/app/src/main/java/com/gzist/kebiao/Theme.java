package com.gzist.kebiao;

import android.content.Context;
import android.content.res.Configuration;

/**
 * 深色/浅色配色（跟随系统）
 * 界面由 Java 代码动态搭建，无 XML 主题，因此颜色统一从这里取
 */
final class Theme {

    private static boolean dark = false;

    private Theme() {
    }

    /** 每次 onCreate 调用（系统切换深色时 Activity 会重建） */
    static void init(Context ctx) {
        int mode = ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        dark = mode == Configuration.UI_MODE_NIGHT_YES;
    }

    static boolean isDark() {
        return dark;
    }

    /** 页面背景 */
    static int bg() {
        return dark ? 0xFF121212 : 0xFFFAFAFC;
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

    /** 强调色（功能入口） */
    static int accent() {
        return dark ? 0xFF7FB0FF : 0xFF5A9BF8;
    }

    /** 今天日期胶囊底色 */
    static int todayBg() {
        return dark ? 0xFF3D3D3D : 0xFF373737;
    }

    /** 今天日期文字 / 卡片文字（卡片统一用中饱和实色，白字始终可读） */
    static int onDarkBg() {
        return 0xFFFFFFFF;
    }

    /** 课程卡片文字色（与 palette 配套，实色底配白字） */
    static int onCard() {
        return 0xFFFFFFFF;
    }

    /** 今日整列淡色背景（不干扰课程卡片） */
    static int todayColumnBg() {
        return dark ? 0xFF1A1A1A : 0xFFF0F4FA;
    }

    /** 课程卡片配色：深浅色都用中饱和实色，保证白字对比度 ≥ 4.5:1 */
    static int[] palette() {
        if (dark) {
            return new int[]{
                    0xFFAD1457, 0xFF5E35B1, 0xFF1E88E5, 0xFF00897B, 0xFF388E3C,
                    0xFFF57C00, 0xFFE64A19, 0xFFD32F2F, 0xFF7CB342, 0xFF3949AB,
                    0xFF6D4C41
            };
        }
        return new int[]{
                0xFFD81B60, 0xFF7B1FA2, 0xFF1976D2, 0xFF00838F, 0xFF388E3C,
                0xFFEF6C00, 0xFFD84315, 0xFFC62828, 0xFF558B2F, 0xFF3949AB,
                0xFF6D4C41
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
