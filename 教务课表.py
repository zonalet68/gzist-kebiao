# -*- coding: utf-8 -*-
"""
教务系统课表获取（学生课表查询-按周次）
流程：企业微信扫码登录(新版CAS) → 换教务会话 → 拉取课表 → 解析保存
接口：POST /jwglxt/kbcx/xskbcxMobile_cxXsKb.html  (xnm=学年, xqm=学期, zs=周次, kblx=1周次/2学期)

2026-12-16 学校 CAS 升级后，账密登录必触发短信二次验证、旧 v1/tickets 链路失效，
登录统一改走企业微信扫码（cas_qr.py），不再需要 login.ini 里的密码。
"""
import requests, re, json, os, sys, configparser, datetime, time

import cas_qr

BASE = "https://jw.gzist.edu.cn"

ROOT_DIR = os.path.dirname(os.path.abspath(__file__))
LOG_DIR = os.path.join(ROOT_DIR, "日志")
os.makedirs(LOG_DIR, exist_ok=True)

# 账号配置文件（外部储存，不存在时自动创建模板）
CONFIG_FILE = os.path.join(ROOT_DIR, "login.ini")

HEADERS = {"User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"}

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

# 各节次的开始 / 结束时间（每节45分钟, 课间休息10分钟, 按学校作息修改）
PERIOD_START = {
    1: "08:20", 2: "09:15", 3: "10:20", 4: "11:15",
    5: "14:00", 6: "14:55", 7: "16:00", 8: "16:55",
    9: "18:40"
}
PERIOD_END = {
    1: "09:05", 2: "10:00", 3: "11:05", 4: "12:00",
    5: "14:45", 6: "15:40", 7: "16:45", 8: "17:40",
    9: "20:00"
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


def load_account():
    """读取 login.ini 里的学号（仅用于日志标注）。

    扫码登录不需要密码，所以这里不再强制要求 password；
    文件缺失时创建模板并继续运行，不影响扫码。
    """
    cfg = configparser.ConfigParser(interpolation=None)   # 关闭插值，允许密码含 %
    if not os.path.exists(CONFIG_FILE):
        cfg["account"] = {"username": "", "password": ""}
        with open(CONFIG_FILE, "w", encoding="utf-8") as f:
            cfg.write(f)
        print(f"[!] 已创建账号配置文件: {CONFIG_FILE}（可填学号，扫码登录不需要密码）")
        return "", ""
    try:
        cfg.read(CONFIG_FILE, encoding="utf-8")
        username = cfg.get("account", "username", fallback="").strip()
        password = cfg.get("account", "password", fallback="")   # 密码不做 strip，保留首尾空格
        return username, password
    except (configparser.Error, OSError) as e:
        print(f"[!] 读取配置文件失败: {e}（不影响扫码登录）")
        return "", ""


USERNAME, PASSWORD = load_account()


# ==================== CAS 统一认证登录（企业微信扫码） ====================

def cas_login(log=print):
    """登录并建立教务会话，返回已登录的 session；失败返回 None

    优先用上次留下的统一认证会话静默续期（不扫码），失败了才出企业微信二维码。
    协议细节见 cas_qr.py：third/oauth 出码 → 扫码 → tempPwd 换票 → authorize
    → 教务 /sso/lyiotlogin 建会话，全程不校验密码、不触发短信验证。
    """
    tag = f"（{USERNAME}）" if USERNAME else ""
    cas_cookies = cas_qr.load_cas_cookies()
    if cas_cookies:
        try:
            log(f"[Login] 复用统一认证会话{tag}（免扫码）...")
            return cas_qr.CasQrLogin().resume(cas_cookies)
        except cas_qr.CasError as e:
            log(f"[~] 复用失败（{e}），改扫码登录")
    log(f"[Login] 企业微信扫码登录{tag}...")
    cli = cas_qr.CasQrLogin()
    s, err = cli.qr_login(log=log, timeout=420)
    if s is None:
        log(f"[!] 扫码登录失败: {err}")
        return None
    cas_qr.save_cas_cookies(cli.cas_cookies())   # 留一份，下次免扫码
    log("[OK] 教务登录成功")
    return s


# ==================== 会话管理 ====================

def load_saved_session():
    """尝试复用已保存的cookie"""
    path = os.path.join(LOG_DIR, "jw_cookies.json")
    if os.path.exists(path):
        try:
            with open(path, "r", encoding="utf-8") as f:
                cookies = json.load(f)
            s = requests.Session()
            s.headers.update(HEADERS)
            s.cookies.update(cookies)
            r = s.post(f"{BASE}/jwglxt/kbcx/xskbcxMobile_cxXsKb.html",
                       data={"xnm": XNM, "xqm": XQM, "kblx": "2", "doType": "app", "xh": ""},
                       timeout=30)
            data = r.json()
            if isinstance(data, dict) and ("kbList" in data or "xsxx" in data):
                print("[OK] 复用已保存的登录会话")
                return s
        except Exception:
            pass
    return None


def save_cookies(s):
    path = os.path.join(LOG_DIR, "jw_cookies.json")
    cookies = {c.name: c.value for c in s.cookies}
    with open(path, "w", encoding="utf-8") as f:
        json.dump(cookies, f, ensure_ascii=False, indent=2)
    print(f"[OK] 会话Cookie已保存: {path}")


# ==================== 课表获取与解析 ====================

def fetch_kb(s, zs=None):
    """获取课表: zs=None 为学期课表(kblx=2)，否则为指定周次(kblx=1)"""
    form = {"xnm": XNM, "xqm": XQM, "doType": "app", "xh": ""}
    if zs:
        form.update({"zs": str(zs), "kblx": "1"})
    else:
        form.update({"kblx": "2"})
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


def derive_sem_start(kb_data, zs):
    """从单周课表响应反推学期起始日(周一)：
    课程实际日期(dateDigitSeparator)按 xqj 归到周一，再减 (zs-1) 周。
    响应里无有效日期时返回 None。"""
    for k in kb_data.get("kbList", []) or []:
        ds = k.get("dateDigitSeparator", "") or ""
        try:
            xqj = int(k.get("xqj") or 0)
        except (ValueError, TypeError):
            xqj = 0
        if len(ds) == 10 and 1 <= xqj <= 7:
            try:
                d = datetime.date(int(ds[0:4]), int(ds[5:7]), int(ds[8:10]))
            except ValueError:
                continue
            monday = d - datetime.timedelta(days=xqj - 1)
            return monday - datetime.timedelta(weeks=zs - 1)
    return None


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
            if not 1 <= zs <= 20:
                print(f"[!] 周次需在 1~20 之间: {zs}，使用当前周")
                zs = None
        except ValueError:
            print(f"[!] 无效的周次参数: {sys.argv[1]}，使用当前周")
            zs = None
    auto = zs is None
    if auto:
        # 先用兜底起始日估算（钳制在 1~20），稍后由接口数据自动校正
        zs = max(1, min(20, current_week()))

    s = load_saved_session()
    if s is None:
        s = cas_login()
        if s is None:
            print("[!] 登录未成功，保留已有会话文件不变")
            sys.exit(1)
        save_cookies(s)

    # 本周课表
    try:
        data_w = fetch_kb(s, zs=zs)
    except Exception as e:
        print(f"[!] 获取课表失败: {e}")
        sys.exit(1)
    # 学期起始日由教务响应反推（课程实际日期 - 周次），换学期/开学日变动自愈
    sem = derive_sem_start(data_w, zs)
    if sem and auto:
        zs2 = current_week(sem)
        if 1 <= zs2 <= 20 and zs2 != zs:
            print(f"   周次校正: 第{zs}周 -> 第{zs2}周（学期起始日 {sem}）")
            time.sleep(1)   # 避免连续请求触发教务风控
            try:
                data2 = fetch_kb(s, zs=zs2)
                data_w = data2
                zs = zs2
                sem = derive_sem_start(data_w, zs) or sem
            except Exception as e:
                print(f"[!] 校正后重取失败，保留第{zs}周数据: {e}")
    monday_base = sem or SEM_START
    if sem is None:
        print(f"[!] 无法从接口推算学期起始日，使用兜底值 {SEM_START}")

    _, week_courses = parse_kb(data_w)
    print(f"\n========== 第{zs}周课表 ==========")
    for c in week_courses:
        t = period_time(c["节次"])
        print(f"{c['星期']:<4} {t:<14} {c['课程']:<24} {c['教室']:<20} {c['教师']}")
    out_w = os.path.join(ROOT_DIR, f"课表_{XNM}_{XQM}_第{zs}周.jpg")
    save_kb_image(week_courses, zs, out_w, monday_base)
    print(f"\n[OK] 第{zs}周课表已保存: {out_w}")


if __name__ == "__main__":
    main()
    os.system("pause")
