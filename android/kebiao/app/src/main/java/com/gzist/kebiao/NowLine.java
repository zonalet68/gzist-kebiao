package com.gzist.kebiao;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;

import java.util.Calendar;

/**
 * 当前时间指示线：仅「显示周 == 本周」且今天在网格内时出现。
 * 每 30 秒自刷新一次，不用外部驱动。
 */
final class NowLine extends View {

    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final String[] start, end;
    private final int basePeriod;
    private final int rowH;
    private final int timeW;
    /** 今天在第几列（0~6）与列宽：指示线只画在今天的列里，不横穿整行 */
    private final int col;
    private final int dayW;

    NowLine(Context c, String[] start, String[] end, int basePeriod, int rowH, int timeW,
            int col, int dayW) {
        super(c);
        this.start = start;
        this.end = end;
        this.basePeriod = basePeriod;
        this.rowH = rowH;
        this.timeW = timeW;
        this.col = col;
        this.dayW = dayW;
        float d = c.getResources().getDisplayMetrics().density;
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeWidth(Math.max(1f, d));
        line.setColor(Theme.nowLine());
        line.setAlpha(190);
        dot.setStyle(Paint.Style.FILL);
        dot.setColor(Theme.nowLine());
        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeWidth(Math.max(1f, d));
        ring.setColor(0xFFFFFFFF);
        setClickable(false);
        setFocusable(false);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        postInvalidateDelayed(1000);
    }

    /** 当前时刻在网格里的 y；不在任何一节课内返回 -1 */
    private float yNow() {
        Calendar c = Calendar.getInstance();
        int now = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE);
        for (int p = basePeriod; p < start.length && p < end.length; p++) {
            int s = minutes(start[p]);
            int e = minutes(end[p]);
            if (s < 0 || e <= s) continue;
            if (now >= s && now <= e) {
                float frac = (now - s) / (float) (e - s);
                return (p - basePeriod + frac) * rowH;
            }
        }
        return -1;
    }

    private static int minutes(String hm) {
        try {
            String[] p = hm.trim().split(":");
            return Integer.parseInt(p[0]) * 60 + Integer.parseInt(p[1]);
        } catch (Exception e) {
            return -1;
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float y = yNow();
        if (y < 0 || y > getHeight()) {
            postInvalidateDelayed(30000);
            return;
        }
        float d = getResources().getDisplayMetrics().density;
        // 只画在「今天」这一列里（原来横穿整个表格，看起来像划了一条红线）
        float x0 = timeW + col * dayW + 2 * d;
        float x1 = timeW + (col + 1) * dayW - 2 * d;
        if (x1 <= x0) {
            postInvalidateDelayed(30000);
            return;
        }
        canvas.drawLine(x0, y, x1, y, line);
        canvas.drawCircle(x0 + 2 * d, y, 3f * d, ring);
        canvas.drawCircle(x0 + 2 * d, y, 1.8f * d, dot);
        postInvalidateDelayed(30000);
    }
}
