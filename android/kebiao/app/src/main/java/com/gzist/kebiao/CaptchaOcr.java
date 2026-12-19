package com.gzist.kebiao;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

/**
 * 验证码本地识别 — 移植自 c版/main.c + _ocr_tmpl.h
 * 服务端验证码: 100x25 PNG, "数字 运算符 数字 =" 算式, 字体/字号固定, 仅颜色随机
 * 方案: 合成白底 -> 前景阈值 -> 列投影分块(4块) -> 归一化10x10 -> 模板库汉明距离匹配
 */
public class CaptchaOcr {

    private static final int GAP_MIN = 2;    // 列分块最小空隙
    private static final int DIST_MAX = 22;  // 模板匹配最大汉明距离(112位中)
    private static final int EQ_DIST = 34;   // 第4块'='放宽距离
    private static final int GRID = 10;
    private static final int[] THRESHOLDS = {96, 64, 40, 24, 12, 6, 140, 200};

    // 模板库（_ocr_tmpl.h 原样移植，33 条）
    private static final char[] TMPL_CH = {
            '*', '*', '*', '*', '*', '+',
            '0', '0', '0', '1', '2', '2', '2', '3', '3', '3',
            '4', '4', '5', '5', '5', '6', '6', '6', '7', '7',
            '8', '8', '8', '9', '9', '='
    };
    private static final int[][] TMPL_BITS = {
            {0x0001, 0x0445, 0xb70d, 0x0000, 0xd1b7, 0x4441, 0x0000},
            {0x0001, 0x0445, 0x930d, 0x0000, 0xd193, 0x4441, 0x0000},
            {0x0001, 0x0444, 0x920d, 0x0000, 0xd092, 0x4441, 0x0000},
            {0x0001, 0x064d, 0xb70d, 0x0000, 0xd1b7, 0x64c1, 0x0000},
            {0x0001, 0x0041, 0x1115, 0x0001, 0x5111, 0x0401, 0x0000},
            {0x0c03, 0x00c0, 0x30ff, 0xfff0, 0xc030, 0x0c03, 0x0000},
            {0x1f0f, 0xe319, 0xc760, 0xd836, 0x0dc7, 0x318f, 0xe000},
            {0x0e0f, 0xe319, 0x8360, 0xd836, 0x0d83, 0x318f, 0xe000},
            {0x1f0f, 0xe7bd, 0xc760, 0xd836, 0x0dc7, 0x7bcf, 0xe000},
            {0x3a1e, 0x87a0, 0x280a, 0x0280, 0xa028, 0x0a1e, 0xf000},
            {0x3b1e, 0xf61c, 0x0301, 0xc0e1, 0xb0e8, 0x781e, 0xf000},
            {0x7b9e, 0xf63c, 0x0301, 0xc0e1, 0xb8e8, 0x781e, 0xf000},
            {0x1b1e, 0xe41c, 0x0300, 0x8060, 0xb060, 0x301e, 0xf000},
            {0x3f9f, 0xf73c, 0x0f1f, 0x87e0, 0x3c03, 0x63df, 0xe000},
            {0x3f1f, 0xf63c, 0x071f, 0x87e0, 0x3c03, 0x63df, 0xe000},
            {0x3f1f, 0xe61c, 0x071f, 0x87e0, 0x1c03, 0x41df, 0xe000},
            {0x0701, 0xc0b0, 0x6c23, 0x18cf, 0xffff, 0x0300, 0xc000},
            {0x0703, 0xc0f0, 0xec33, 0x18cf, 0xffff, 0x0300, 0xc000},
            {0x3b8e, 0xe300, 0xee3b, 0x88f0, 0x0c07, 0x63de, 0xe000},
            {0x3b8e, 0xe300, 0xec3b, 0x8870, 0x0c03, 0x41de, 0xe000},
            {0x3b8e, 0xe300, 0xee3b, 0xccf0, 0x1c07, 0x63de, 0xe000},
            {0x0f07, 0xe389, 0xc06f, 0x1fe7, 0x1d83, 0x31cf, 0xe000},
            {0x0f8f, 0xe389, 0xc06f, 0x9ff7, 0x1d83, 0x71cf, 0xe000},
            {0x1f8f, 0xe399, 0xc07f, 0x9ff7, 0x1d83, 0x71cf, 0xf000},
            {0x7bde, 0xf01c, 0x0e03, 0x80c0, 0xb02c, 0x0a06, 0x8000},
            {0x7bde, 0xf018, 0x0603, 0x80c0, 0xb028, 0x0a06, 0x8000},
            {0x1f1f, 0xf71d, 0xc73f, 0x8fe7, 0x1d83, 0x71cf, 0xe000},
            {0x1f0f, 0xe71d, 0xc71f, 0x07c7, 0x1d83, 0x71cf, 0xe000},
            {0x3f9f, 0xf71d, 0xc73f, 0x8fe7, 0x1d83, 0x71df, 0xf000},
            {0x1f0f, 0xe719, 0x8371, 0xcff1, 0xfc07, 0x238f, 0xe000},
            {0x1f0f, 0xe71d, 0x8371, 0xdff3, 0xfc07, 0x338f, 0xe000},
            {0x003f, 0xf003, 0xff00, 0x0000, 0x0000, 0xffff, 0xf000}
    };

    /** 识别 PNG 验证码算式，返回计算结果字符串；失败返回 null */
    public static String recognize(byte[] png) {
        Bitmap bmp = BitmapFactory.decodeByteArray(png, 0, png.length);
        if (bmp == null) return null;
        int w = bmp.getWidth(), h = bmp.getHeight();
        // 先校验尺寸再分配像素数组，防止异常图片导致 OOM
        if (w < 8 || h < 4 || w > 500 || h > 200) {
            bmp.recycle();
            return null;
        }
        int[] px = new int[w * h];
        bmp.getPixels(px, 0, w, 0, 0, w, h);
        bmp.recycle();
        return recognizePixels(px, w, h);
    }

    /** 核心识别（纯像素算法，与平台无关） */
    public static String recognizePixels(int[] px, int w, int h) {
        if (w < 8 || h < 4 || w > 500 || h > 200) return null;
        for (int thr : THRESHOLDS) {
            byte[] fg = foreground(px, thr);
            String r = tryOnce(fg, w, h);
            if (r != null) return r;
        }
        return null;
    }

    /** RGBA(预乘) -> 合成白底 -> 前景矩阵(0/1) */
    private static byte[] foreground(int[] px, int thr) {
        byte[] fg = new byte[px.length];
        for (int i = 0; i < px.length; i++) {
            int c = px[i];
            int a = (c >>> 24) & 0xff;
            int r = (c >>> 16) & 0xff, g = (c >>> 8) & 0xff, b = c & 0xff;
            if (a < 255) {  // 预乘 alpha 合成白底: out = pre + (255-a)
                r = Math.min(255, r + (255 - a));
                g = Math.min(255, g + (255 - a));
                b = Math.min(255, b + (255 - a));
            }
            fg[i] = (byte) (((255 - r) + (255 - g) + (255 - b)) > thr ? 1 : 0);
        }
        return fg;
    }

    /** 列投影分块, 返回块数, blocks[i] = {x0, x1} */
    private static int splitCols(byte[] fg, int w, int h, int[][] blocks, int maxb) {
        if (w > 512) return 0;
        boolean[] col = new boolean[w];
        for (int x = 0; x < w; x++) {
            for (int y = 0; y < h; y++) {
                if (fg[y * w + x] != 0) {
                    col[x] = true;
                    break;
                }
            }
        }
        int nb = 0, start = -1, gap = 0;
        for (int x = 0; x < w; x++) {
            if (col[x]) {
                if (start < 0) start = x;
                gap = 0;
            } else if (start >= 0) {
                gap++;
                if (gap >= GAP_MIN) {
                    if (nb < maxb) {
                        blocks[nb][0] = start;
                        blocks[nb][1] = x - gap;
                        nb++;
                    }
                    start = -1;
                }
            }
        }
        if (start >= 0 && nb < maxb) {
            blocks[nb][0] = start;
            blocks[nb][1] = w - 1;
            nb++;
        }
        return nb;
    }

    /** 字符粘连不足4块时: 最宽块在列投影局部最小处补一刀 */
    private static int splitWidest(byte[] fg, int w, int h, int[][] blocks, int nb, int maxb) {
        if (nb < 1 || nb >= maxb) return nb;
        int wi = -1, wmax = 0;
        for (int i = 0; i < nb; i++) {
            int bw = blocks[i][1] - blocks[i][0] + 1;
            if (bw > wmax) {
                wmax = bw;
                wi = i;
            }
        }
        if (wi < 0 || wmax < 10) return nb;

        int x0 = blocks[wi][0], x1 = blocks[wi][1];
        int bestx = -1, bestv = Integer.MAX_VALUE;
        for (int x = x0 + 2; x <= x1 - 2; x++) {
            int c = 0, cl = 0, cr = 0;
            for (int y = 0; y < h; y++) {
                if (fg[y * w + x] != 0) c++;
                if (fg[y * w + x - 1] != 0) cl++;
                if (fg[y * w + x + 1] != 0) cr++;
            }
            if (c <= cl && c <= cr && c < bestv) {
                bestv = c;
                bestx = x;
            }
        }
        if (bestx < 0) return nb;

        for (int i = nb; i > wi + 1; i--) {
            blocks[i][0] = blocks[i - 1][0];
            blocks[i][1] = blocks[i - 1][1];
        }
        int ox1 = blocks[wi][1];
        blocks[wi][1] = bestx - 1;
        blocks[wi + 1][0] = bestx + 1;
        blocks[wi + 1][1] = ox1;
        return nb + 1;
    }

    /** 块 -> 行裁剪 -> 归一化10x10(覆盖率>0.35) -> 打包 7x16bit */
    private static boolean extract(byte[] fg, int w, int h, int x0, int x1, int[] out) {
        int y0 = -1, y1 = -1;
        for (int y = 0; y < h; y++) {
            for (int x = x0; x <= x1; x++) {
                if (fg[y * w + x] != 0) {
                    if (y0 < 0) y0 = y;
                    y1 = y;
                    break;
                }
            }
        }
        if (y0 < 0) return false;
        int bh = y1 - y0 + 1, bw = x1 - x0 + 1;
        char[] bits = new char[GRID * GRID];
        int k = 0;
        for (int gy = 0; gy < GRID; gy++) {
            int yy0 = y0 + gy * bh / GRID;
            int yy1 = y0 + (gy + 1) * bh / GRID;
            for (int gx = 0; gx < GRID; gx++) {
                int xx0 = x0 + gx * bw / GRID;
                int xx1 = x0 + (gx + 1) * bw / GRID;
                int cnt = 0, tot = 0;
                for (int y = yy0; y < yy1; y++) {
                    for (int x = xx0; x < xx1; x++) {
                        tot++;
                        if (fg[y * w + x] != 0) cnt++;
                    }
                }
                if (tot <= 0) tot = 1;
                bits[k++] = (cnt * 100 > tot * 35) ? '1' : '0';
            }
        }
        char[] sb = new char[112];
        System.arraycopy(bits, 0, sb, 0, 100);
        for (int i = 100; i < 112; i++) sb[i] = '0';
        for (int i = 0; i < 7; i++) {
            int v = 0;
            for (int j = 0; j < 16; j++) {
                v = (v << 1) | (sb[i * 16 + j] - '0');
            }
            out[i] = v & 0xffff;
        }
        return true;
    }

    private static int popcount16(int v) {
        return Integer.bitCount(v & 0xffff);
    }

    private static char match(int[] bits, int[] distOut) {
        int best = 9999;
        char ch = 0;
        for (int i = 0; i < TMPL_CH.length; i++) {
            int d = 0;
            for (int j = 0; j < 7; j++) {
                d += popcount16(bits[j] ^ TMPL_BITS[i][j]);
            }
            if (d < best) {
                best = d;
                ch = TMPL_CH[i];
            }
        }
        if (distOut != null) distOut[0] = best;
        return best <= DIST_MAX ? ch : 0;
    }

    private static int distTo(int[] bits, char ch) {
        int best = 9999;
        for (int i = 0; i < TMPL_CH.length; i++) {
            if (TMPL_CH[i] != ch) continue;
            int d = 0;
            for (int j = 0; j < 7; j++) {
                d += popcount16(bits[j] ^ TMPL_BITS[i][j]);
            }
            if (d < best) best = d;
        }
        return best;
    }

    private static String tryOnce(byte[] fg, int w, int h) {
        int[][] blocks = new int[8][2];
        int nb = splitCols(fg, w, h, blocks, 8);
        for (int pass = 0; pass < 3 && nb < 4; pass++) {
            nb = splitWidest(fg, w, h, blocks, nb, 8);
        }
        if (nb != 4) return null;

        char[] cs = new char[4];
        int[][] bs = new int[4][7];
        for (int i = 0; i < 4; i++) {
            if (!extract(fg, w, h, blocks[i][0], blocks[i][1], bs[i])) return null;
            cs[i] = match(bs[i], null);
            if (cs[i] == 0) return null;
        }
        if (cs[0] < '0' || cs[0] > '9' || cs[2] < '0' || cs[2] > '9') return null;
        if (cs[1] != '+' && cs[1] != '*' && cs[1] != '-' && cs[1] != '/') return null;
        if (cs[3] != '=' && distTo(bs[3], '=') > EQ_DIST) return null;

        int a = cs[0] - '0', b = cs[2] - '0', r = -1;
        switch (cs[1]) {
            case '+': r = a + b; break;
            case '*': r = a * b; break;
            case '-': r = a - b; break;
            case '/': if (b != 0) r = a / b; break;
        }
        return r < 0 ? null : String.valueOf(r);
    }
}
