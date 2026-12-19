package com.gzist.kebiao;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;

/**
 * 课表网格底图：今日整列淡色 + 节次/星期分隔线。
 * 单独一个 View 画完，避免几十个 1px View 增加布局层级。
 */
final class GridBackdrop extends View {

    private final Paint fill = new Paint();
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int cols;          // 7
    private final int rows;          // 可见节次行数
    private final int timeW;         // 左侧时间列宽
    private final int rowH;
    private final int dayW;
    private final int todayCol;      // -1 表示本周不含今天

    GridBackdrop(Context c, int cols, int rows, int timeW, int dayW, int rowH, int todayCol) {
        super(c);
        this.cols = cols;
        this.rows = rows;
        this.timeW = timeW;
        this.dayW = dayW;
        this.rowH = rowH;
        this.todayCol = todayCol;
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(Theme.todayColumnBg());
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeWidth(Math.max(1f, c.getResources().getDisplayMetrics().density * 0.7f));
        line.setColor(Theme.gridLine());
        setClickable(false);
        setFocusable(false);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        if (todayCol >= 0) {
            float left = timeW + todayCol * (float) dayW;
            canvas.drawRect(left, 0, left + dayW, h, fill);
        }

        // 横线：每节一行（上下边界都画，最后一行的底边自然落在网格底部）
        for (int r = 0; r <= rows; r++) {
            float y = Math.min(h - 1, r * (float) rowH);
            canvas.drawLine(0, y, w, y, line);
        }
        // 竖线：时间列右侧 + 每天的分界
        canvas.drawLine(timeW - 0.5f, 0, timeW - 0.5f, h, line);
        for (int i = 1; i < cols; i++) {
            float x = Math.min(w - 1, timeW + i * (float) dayW);
            canvas.drawLine(x, 0, x, h, line);
        }
    }
}
