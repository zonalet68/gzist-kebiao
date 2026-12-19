# -*- coding: utf-8 -*-
"""
课表获取与出图（与 Android App 3.15 同口径）

流程：复用本地已保存会话 → 一次拉整学期课程 → 按 zcd 本地拆周 → 渲染 JPG
接口：POST /jwglxt/kbcx/xskbcxMobile_cxXsKb.html  (xnm=学年, xqm=学期, kblx=2 整学期)

登录由外部工具完成，本脚本只读取 日志/jw_cookies.json，不保存任何密码或凭据。
"""
import requests, re, json, os, sys, datetime

BASE = "https://jw.gzist.edu.cn"

ROOT_DIR = os.path.dirname(os.path.abspath(__file__))
LOG_DIR = os.path.join(ROOT_DIR, "日志")
os.makedirs(LOG_DIR, exist_ok=True)

HEADERS = {"User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"}
MAX_WEEK_CAP = 30

# 学年学期按学年历自动推导（xqm: 3=1学期, 12=2学期），无需随学期改代码
def current_xnm_xqm():
    """8月~次年1月=上学期(3)；2~7月=下学期(12)；xnm 取学年起始年"""
    t = datetime.date.today()
    if t.month >= 8:
        return str(t.year), "3"
    if t.month == 1:
        return str(t.year - 1), "3"
    return str(t.year - 1), "12"


XNM, XQM = current_xnm_xqm()
SEM_START = datetime.date(2026, 8, 31)   # 兜底学期起始日(周一)，仅从接口推算失败时使用

# 各节次的开始 / 结束时间（与 Android 端 Reminders.PERIOD_START / PERIOD_END 一致，共 10 节）
PERIOD_START = {
    1: "08:20", 2: "09:15", 3: "10:20", 4: "11:15",
    5: "14:00", 6: "14:55", 7: "16:00", 8: "16:55",
    9: "18:40", 10: "19:35"
}
PERIOD_END = {
    1: "09:05", 2: "10:00", 3: "11:05", 4: "12:00",
    5: "14:45", 6: "15:40", 7: "16:45", 8: "17:40",
    9: "19:25", 10: "20:00"
}


def period_time(jcor):
    """从节次(如 '1-2' 或 '3')提取起止节次, 返回完整时间段"""
    try:
        parts = str(jcor).replace("节", "").split("-")
        first = int(parts[0])
        last = int(parts[1]) if len(parts) > 1 else first
        s = PERIOD_START.get(first, "")
        e = PERIOD_END.get(last, "")
        if s and e:
            return f"{s}-{e}"
        return ""
    except (ValueError, IndexError):
        return ""


# ==================== 会话管理 ====================

def load_saved_session():
    """从 日志/jw_cookies.json 复用已保存的会话；登录由外部工具负责"""
    path = os.path.join(LOG_DIR, "jw_cookies.json")
    if not os.path.exists(path):
        return None
    try:
        with open(path, "r", encoding="utf-8") as fp:
            cookies = json.load(fp)
        s = requests.Session()
        s.headers.update(HEADERS)
        s.cookies.update(cookies)
        return s
    except Exception as e:
        print(f"[!] 读取会话失败: {e}")
        return None


# ==================== 课表获取与解析 ====================

def fetch_kb(s):
    """一次拉整学期课程（kblx=2，不带 zs）"""
    form = {"xnm": XNM, "xqm": XQM, "doType": "app", "xh": "", "kblx": "2"}
    r = s.post(f"{BASE}/jwglxt/kbcx/xskbcxMobile_cxXsKb.html", data=form, timeout=30)
    if r.status_code != 200:
        raise RuntimeError(f"课表接口返回 {r.status_code}")
    try:
        return r.json()
    except Exception:
        raise RuntimeError("课表接口返回非JSON（会话可能已失效）")


WEEK_CN = {1: "周一", 2: "周二", 3: "周三", 4: "周四", 5: "周五", 6: "周六", 7: "周日"}


def parse_kb(data):
    """解析课表JSON -> (学生信息, 课程列表)"""
    kb_list = data.get("kbList", []) or []
    xsxx = data.get("xsxx", {}) or {}
    courses = []
    for k in kb_list:
        try:
            xqj = int(k.get("xqj") or 0)
        except ValueError:
            xqj = 0
        courses.append({
            "课程": k.get("kcmc", ""),
            "课程代码": k.get("kch", ""),
            "学分": k.get("xf", ""),
            "星期": WEEK_CN.get(xqj, k.get("xqj", "")),
            "节次": k.get("jcor", ""),
            "周次": k.get("zcd", ""),
            "教室": (k.get("cdmc") or "").strip(),
            "校区": k.get("xqmc", ""),
            "教师": (k.get("xm") or "").strip(),
            "课程类型": k.get("kcxzmc", ""),
        })
    return xsxx, courses


def current_week(sem_start=None):
    """根据学期起始日(周一)计算当前周次；缺省用兜底 SEM_START"""
    base = sem_start or SEM_START
    return max(1, (datetime.date.today() - base).days // 7 + 1)


def weeks_of(zcd):
    """解析 zcd，与 Android 端 KbEngine.weeksOf 同口径：
    按顿号/逗号分段，单双周只作用于所在段，上限 MAX_WEEK_CAP。
    支持 1-16周、1-8周,10-16周、1-15周(单)、第3-4周、5周、2、5、8、1-5、7-11单、12-16双。"""
    s = str(zcd or "").replace(" ", "").replace("（", "(").replace("）", ")")
    for a, b in (("、", ","), ("，", ","), ("；", ","), (";", ","),
                 ("～", "-"), ("~", "-"), ("—", "-"), ("－", "-")):
        s = s.replace(a, b)
    out = set()
    for part in s.split(","):
        odd, even = "单" in part, "双" in part
        for m in re.finditer(r"(\d{1,2})(?:-(\d{1,2}))?", part):
            a = int(m.group(1))
            b = int(m.group(2)) if m.group(2) else a
            if b < a:
                a, b = b, a
            for w in range(a, min(b, MAX_WEEK_CAP) + 1):
                if w < 1 or (odd and w % 2 == 0) or (even and w % 2 == 1):
                    continue
                out.add(w)
    return out


def courses_in_week(courses, week):
    """按 zcd 取某一周课程；解析不出周次的课视为全周显示"""
    out = []
    for c in courses:
        ws = weeks_of(c["周次"])
        if not ws or week in ws:
            out.append(c)
    return out


def term_max_week(courses):
    """周次上限取整学期课程 zcd 的最大周，不写死 18/20；无有效 zcd 时退回当前周"""
    m = 0
    for c in courses:
        ws = weeks_of(c["周次"])
        if ws:
            m = max(m, max(ws))
    return max(1, min(m or current_week(), MAX_WEEK_CAP))


def derive_sem_start(kb_data):
    """从整学期响应反推学期起始日(周一)，与 Android 端 semStartFromAllWeeks 同口径：
    取课程日期出现最多的周一，再把这些课的 zcd 周次集合求交；
    交集恰好剩一个周次 w 时，起始日 = 该周一 - (w-1) 周。"""
    count, by_monday = {}, {}
    for k in kb_data.get("kbList", []) or []:
        ds = k.get("dateDigitSeparator", "") or ""
        try:
            xqj = int(k.get("xqj") or 0)
        except (ValueError, TypeError):
            continue
        if len(ds) != 10 or not 1 <= xqj <= 7:
            continue
        try:
            d = datetime.date(int(ds[0:4]), int(ds[5:7]), int(ds[8:10]))
        except ValueError:
            continue
        monday = d - datetime.timedelta(days=xqj - 1)
        count[monday] = count.get(monday, 0) + 1
        by_monday.setdefault(monday, []).append(k)
    if not count:
        return None
    top = max(count, key=lambda m: count[m])
    inter = None
    for k in by_monday[top]:
        ws = weeks_of(k.get("zcd", "") or "")
        if not ws:
            continue
        inter = set(ws) if inter is None else inter & ws
        if len(inter) <= 1:
            break
    if not inter or len(inter) != 1:
        return None
    return top - datetime.timedelta(weeks=next(iter(inter)) - 1)


# ==================== 课表图片生成 ====================

# WakeUp课程表风格卡片配色（中饱和实色 + 白字，对比度 ≥ 4.5:1）
CARD_PALETTE = [
    (216, 27, 96), (123, 31, 162), (25, 118, 210), (0, 131, 143), (56, 142, 60),
    (239, 108, 0), (216, 67, 21), (198, 40, 40), (85, 139, 47), (57, 73, 171),
    (109, 76, 65),
]


def _wrap_text(draw, text, font, max_width):
    """按像素宽度将文本折行，返回行列表（支持已有的 \\n 换行）"""
    lines = []
    for segment in str(text).split("\n"):
        cur = ""
        for ch in segment:
            test = cur + ch
            if draw.textlength(test, font=font) <= max_width:
                cur = test
            else:
                if cur:
                    lines.append(cur)
                cur = ch
        if cur:
            lines.append(cur)
    return lines or [""]


def save_kb_image(week_courses, zs, out_path, sem_start=None):
    """将周课表渲染为 WakeUp课程表 App 风格的网格 JPG 图片"""
    from PIL import Image, ImageDraw, ImageFont

    font_path = r"C:\Windows\Fonts\simhei.ttf"
    font_title = ImageFont.truetype(font_path, 27)
    font_sub = ImageFont.truetype(font_path, 14)
    font_head = ImageFont.truetype(font_path, 17)
    font_date = ImageFont.truetype(font_path, 14)
    font_month = ImageFont.truetype(font_path, 15)
    font_period = ImageFont.truetype(font_path, 16)
    font_time = ImageFont.truetype(font_path, 12)
    font_course = ImageFont.truetype(font_path, 16)
    font_info = ImageFont.truetype(font_path, 13)

    # ---- 课程解析到 (星期列, 起止节次) ----
    day_rev = {v: k for k, v in WEEK_CN.items()}   # "周一"->1 ... "周日"->7

    def parse_jcor(jcor):
        try:
            p = str(jcor).replace("节", "").split("-")
            first = int(p[0])
            last = int(p[1]) if len(p) > 1 else first
            return first, last
        except ValueError:
            return None, None

    entries = []
    for c in week_courses:
        d = day_rev.get(c["星期"])
        if d is None:
            m = re.search(r"[1-7]", str(c["星期"]))
            d = int(m.group(1)) if m else None   # 兼容 "1" / "星期一" 等格式
        s, e = parse_jcor(c["节次"])
        if d and s:
            s = max(1, min(s, max(PERIOD_START)))
            e = max(s, min(e if e else s, max(PERIOD_START)))
            entries.append((d, s, e, c))
    days = list(range(1, 8))               # 固定显示周一~周日
    n_period = max(PERIOD_START)           # 固定显示全部节次

    # 课程名 -> 固定颜色（用哈希保证同一门课跨周颜色一致）
    color_map = {}
    for _, _, _, c in entries:
        name = c["课程"]
        if name not in color_map:
            color_map[name] = CARD_PALETTE[
                __import__("zlib").crc32(name.encode("utf-8")) % len(CARD_PALETTE)]

    # ---- 布局尺寸 ----
    margin, title_h, head_h = 12, 52, 48
    time_w, day_w, row_h, gap = 42, 80, 94, 3
    total_w = margin * 2 + time_w + day_w * len(days)
    total_h = margin + title_h + head_h + row_h * n_period + margin

    monday = (sem_start or SEM_START) + datetime.timedelta(weeks=zs - 1)

    img = Image.new("RGB", (total_w, total_h), (250, 250, 252))
    draw = ImageDraw.Draw(img)

    # 标题 + 日期范围
    title = f"第{zs}周课表"
    tw = draw.textlength(title, font=font_title)
    draw.text(((total_w - tw) / 2, margin), title, fill=(40, 40, 40), font=font_title)
    sunday = monday + datetime.timedelta(days=6)
    rng = f"{monday.year}/{monday.month}/{monday.day} - "
    rng += (f"{sunday.year}/" if sunday.year != monday.year else "") + f"{sunday.month}/{sunday.day}"
    rw = draw.textlength(rng, font=font_sub)
    draw.text(((total_w - rw) / 2, margin + 34), rng, fill=(110, 110, 110), font=font_sub)

    y0 = margin + title_h          # 表头起始
    gy = y0 + head_h               # 网格起始
    gx = margin + time_w

    # 今日整列淡色背景（在网格线之前绘制，不干扰卡片）
    today = datetime.date.today()
    today_col = (today - monday).days
    if 0 <= today_col < 7:
        draw.rectangle([gx + today_col * day_w, gy, gx + (today_col + 1) * day_w, gy + row_h * n_period],
                       fill=(236, 242, 252))

    # 网格线：列分隔 + 行分隔，让"课表"有格子结构
    grid_color = (225, 228, 234)
    for i in range(len(days) + 1):
        x = gx + i * day_w
        draw.line([(x, gy), (x, gy + row_h * n_period)], fill=grid_color, width=1)
    for p in range(n_period + 1):
        y = gy + p * row_h
        draw.line([(gx, y), (gx + day_w * len(days), y)], fill=grid_color, width=1)

    # 左上角月份
    ms = str(monday.month)
    mw = draw.textlength(ms, font=font_month)
    draw.text((margin + (time_w - mw) / 2, y0 + 4), ms, fill=(70, 70, 70), font=font_month)
    uw = draw.textlength("月", font=font_time)
    draw.text((margin + (time_w - uw) / 2, y0 + 24), "月", fill=(150, 150, 150), font=font_time)

    # 表头：星期单字 + 日期号（今天深色圆角高亮）
    for i, d in enumerate(days):
        x = gx + i * day_w
        date = monday + datetime.timedelta(days=d - 1)
        ch = WEEK_CN[d][1]         # "周一"->"一"
        cw = draw.textlength(ch, font=font_head)
        draw.text((x + (day_w - cw) / 2, y0 + 4), ch, fill=(70, 70, 70), font=font_head)
        ds = str(date.day)
        dw = draw.textlength(ds, font=font_date)
        cx = x + day_w / 2
        if date == today:
            draw.rounded_rectangle([cx - dw / 2 - 7, y0 + 24, cx + dw / 2 + 7, y0 + 44],
                                   radius=6, fill=(55, 55, 55))
            dcol = "white"
        else:
            dcol = (100, 100, 100)
        draw.text((cx - dw / 2, y0 + 26), ds, fill=dcol, font=font_date)

    # 左侧时间列（节次号置顶 + 起止时间）
    for p in range(1, n_period + 1):
        y = gy + (p - 1) * row_h
        num = str(p)
        nw = draw.textlength(num, font=font_period)
        draw.text((margin + (time_w - nw) / 2, y + 6), num, fill=(90, 90, 90), font=font_period)
        for k, t in enumerate((PERIOD_START.get(p, ""), PERIOD_END.get(p, ""))):
            tkw = draw.textlength(t, font=font_time)
            draw.text((margin + (time_w - tkw) / 2, y + 26 + k * 13), t,
                      fill=(110, 110, 110), font=font_time)

    # 课程卡片（跨节次合并，文字左上对齐）
    for d, s, e, c in entries:
        x = gx + (d - 1) * day_w + gap
        y = gy + (s - 1) * row_h + gap
        w, h = day_w - gap * 2, (e - s + 1) * row_h - gap * 2
        draw.rounded_rectangle([x, y, x + w, y + h], radius=7, fill=color_map[c["课程"]])
        info = " ".join(v for v in (c["校区"], c["教室"]) if v)
        teacher = c.get("教师", "")
        lines = [(seg, font_course, 20) for seg in _wrap_text(draw, c["课程"], font_course, w - 14)]
        if info:
            lines += [("@" + seg if i == 0 else seg, font_info, 16)
                      for i, seg in enumerate(_wrap_text(draw, info, font_info, w - 14))]
        if teacher:
            lines += [("师:" + seg if i == 0 else seg, font_info, 16)
                      for i, seg in enumerate(_wrap_text(draw, teacher, font_info, w - 14))]
        ty = y + 7
        drawn = 0
        for seg, f, lh in lines:
            if ty + lh > y + h - 3:    # 超出卡片则截断，末尾加省略号
                if drawn:
                    draw.text((x + 7, ty - lh), "…", fill="white", font=f)
                break
            draw.text((x + 7, ty), seg, fill="white", font=f)
            ty += lh
            drawn += 1

    # 无课空态：明确提示，避免空白图被误认为加载失败
    if not entries:
        tip = "本周暂无课程"
        tw = draw.textlength(tip, font=font_head)
        draw.text(((total_w - tw) / 2, gy + row_h * 3), tip, fill=(140, 140, 140), font=font_head)

    img.save(out_path, "JPEG", quality=95)


# ==================== 主流程 ====================

def main():
    # 命令行参数: python 教务课表.py [周次]  例如 python 教务课表.py 8
    zs = None
    if len(sys.argv) > 1:
        try:
            zs = int(sys.argv[1])
        except ValueError:
            print(f"[!] 无效的周次参数: {sys.argv[1]}，使用当前周")

    s = load_saved_session()
    if s is None:
        print("[!] 未找到 日志/jw_cookies.json，请先用登录工具生成会话文件")
        sys.exit(1)
    try:
        data = fetch_kb(s)
        _, courses = parse_kb(data)
    except Exception as e:
        print(f"[!] 获取课表失败（会话可能已失效）: {e}")
        sys.exit(1)
    if not courses:
        print("[!] 未获取到课程，会话可能已失效，请重新生成 日志/jw_cookies.json")
        sys.exit(1)

    limit = term_max_week(courses)
    sem = derive_sem_start(data) or SEM_START
    if sem == SEM_START:
        print(f"[!] 无法从接口推算学期起始日，使用兜底值 {SEM_START}")
    if zs is None or not 1 <= zs <= limit:
        if zs is not None:
            print(f"[!] 周次需在 1~{limit} 之间: {zs}，改用当前周")
        zs = max(1, min(limit, current_week(sem)))

    week_courses = courses_in_week(courses, zs)
    print(f"\n========== 第{zs}周课表（整学期共 {limit} 周，本地按 zcd 拆周）==========")
    for c in week_courses:
        t = period_time(c["节次"])
        print(f"{c['星期']:<4} {t:<14} {c['课程']:<24} {c['教室']:<20} {c['教师']}")
    out_w = os.path.join(ROOT_DIR, f"课表_{XNM}_{XQM}_第{zs}周.jpg")
    save_kb_image(week_courses, zs, out_w, sem)
    print(f"\n[OK] 第{zs}周课表已保存: {out_w}")


if __name__ == "__main__":
    main()
    os.system("pause")
