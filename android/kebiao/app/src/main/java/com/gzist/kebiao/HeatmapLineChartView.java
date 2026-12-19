package com.gzist.kebiao;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;

/**
 * 学期热力曲线：x = 周次(1~30)，y = 当天节数。
 * 7 条三次贝塞尔平滑曲线（周一~周日），含网格、周次刻度、当前周标记与图例。
 * 曲线颜色为固定调色板（深浅色模式均可读），网格与文字跟随 Theme。
 */
final class HeatmapLineChartView extends View {

    private static final int WEEKS = 30;
    private static final String[] DAY = {"", "周一", "周二", "周三", "周四", "周五", "周六", "周日"};
    private static final int[] COLORS = {
            0xFFEF5350, 0xFFAB47BC, 0xFF5C6BC0, 0xFF29B6F6,
            0xFF66BB6A, 0xFFFFA726, 0xFF8D6E63
    };

    private final int[][] heat = new int[WEEKS + 1][8];
    private int curWeek;
    private int maxV = 1;
    private boolean hasData;

    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint grid = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint txt = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);

    HeatmapLineChartView(Context ctx) {
        super(ctx);
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeWidth(dp(2));
        line.setStrokeCap(Paint.Cap.ROUND);
        line.setStrokeJoin(Paint.Join.ROUND);
        txt.setTextSize(dp(9));
    }

    /** heat[周1..20][星期1..7] = 当天节数；curWeek 为当前周（画竖线标记，<=0 不画） */
    void setData(int[][] data, int curWeek) {
        for (int w = 1; w <= WEEKS; w++) {
            for (int d = 1; d <= 7; d++) {
                heat[w][d] = data[w][d];
                if (heat[w][d] > maxV) maxV = heat[w][d];
            }
        }
        this.curWeek = curWeek;
        hasData = true;
        invalidate();
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density + 0.5f;
    }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        // 内容宽：左 y 轴 + 每周一格 + 右留白；高：曲线区 + 周次刻度 + 图例
        int w = (int) (dp(30) + WEEKS * dp(16) + dp(10));
        int h = (int) (dp(14) + dp(150) + dp(18) + dp(22));
        setMeasuredDimension(
                resolveSizeAndState(w, wSpec, 0),
                resolveSizeAndState(h, hSpec, 0));
    }

    @Override
    protected void onDraw(Canvas c) {
        super.onDraw(c);
        if (!hasData) return;
        float padL = dp(26), padR = dp(8), padT = dp(14);
        float chartH = dp(150);
        float stepW = (getWidth() - padL - padR) / WEEKS;
        float baseY = padT + chartH;

        int labelColor = Theme.label();
        int faintColor = Theme.faint();

        // ---- 横向网格 + y 轴刻度（0 / 半高 / 满） ----
        grid.setColor((faintColor & 0x00FFFFFF) | 0x2E000000);
        grid.setStrokeWidth(dp(0.6f));
        txt.setColor(faintColor);
        for (int i = 0; i <= 2; i++) {
            float y = baseY - chartH * i / 2f;
            c.drawLine(padL, y, getWidth() - padR, y, grid);
            String v = String.valueOf(maxV * i / 2);
            c.drawText(v, padL - dp(4) - txt.measureText(v), y + dp(3), txt);
        }

        // ---- 当前周竖线标记 ----
        if (curWeek >= 1 && curWeek <= WEEKS) {
            float x = padL + (curWeek - 0.5f) * stepW;
            Paint cur = new Paint(Paint.ANTI_ALIAS_FLAG);
            cur.setColor((Theme.accent() & 0x00FFFFFF) | 0x55000000);
            cur.setStrokeWidth(dp(1));
            c.drawLine(x, padT, x, baseY, cur);
        }

        // ---- 周次刻度（每 2 周标一个） ----
        txt.setColor(faintColor);
        txt.setTextAlign(Paint.Align.CENTER);
        for (int w = 1; w <= WEEKS; w += 2) {
            c.drawText(String.valueOf(w), padL + (w - 0.5f) * stepW, baseY + dp(13), txt);
        }
        txt.setTextAlign(Paint.Align.LEFT);

        // ---- 7 条贝塞尔平滑曲线 + 数据点 ----
        for (int d = 1; d <= 7; d++) {
            line.setColor(COLORS[d - 1]);
            dot.setColor(COLORS[d - 1]);
            Path path = new Path();
            float prevX = 0, prevY = 0;
            boolean started = false;
            for (int w = 1; w <= WEEKS; w++) {
                float x = padL + (w - 0.5f) * stepW;
                float y = baseY - chartH * heat[w][d] / maxV;
                if (!started) {
                    path.moveTo(x, y);
                    started = true;
                } else {
                    // 三次贝塞尔：控制点取相邻两点中点横坐标，纵坐标各自保持，曲线平滑且单调性好
                    float mx = (prevX + x) / 2f;
                    path.cubicTo(mx, prevY, mx, y, x, y);
                }
                c.drawCircle(x, y, dp(1.6f), dot);
                prevX = x;
                prevY = y;
            }
            c.drawPath(path, line);
        }

        // ---- 图例（色点 + 周X） ----
        float ly = baseY + dp(18) + dp(11);
        txt.setColor(labelColor);
        float lx = padL;
        float itemW = (getWidth() - padL - padR) / 7f;
        for (int d = 1; d <= 7; d++) {
            dot.setColor(COLORS[d - 1]);
            float cx = lx + dp(4);
            c.drawCircle(cx, ly - dp(3), dp(3), dot);
            c.drawText(DAY[d], cx + dp(6), ly, txt);
            lx += itemW;
        }
    }
}
