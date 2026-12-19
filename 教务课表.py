# -*- coding: utf-8 -*-
"""教务课表 - 企业微信扫码登录 → 直接出课表图片（无JSON）
用法：python 教务课表.py         当前周
      python 教务课表.py 8       第8周
"""
import os, re, sys, time, datetime, zlib, requests

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import cas_qr

# ==================== 配置 ====================
BASE_DIR = os.path.dirname(os.path.abspath(__file__))
LOG_DIR = os.path.join(BASE_DIR, "日志")
os.makedirs(LOG_DIR, exist_ok=True)

JW_BASE = "https://jw.gzist.edu.cn"
KB_URL = JW_BASE + "/jwglxt/kbcx/xskbcxMobile_cxXsKb.html"
GNMKDM = "N2154"                          # 课表菜单号，缺了会被当非法请求
SEM_START = datetime.date(2026, 8, 31)    # 兜底学期起始日（周一），仅反推失败时使用

PERIOD_START = {1: "08:20", 2: "09:15", 3: "10:20", 4: "11:15", 5: "14:00",
                6: "14:55", 7: "16:00", 8: "16:55", 9: "18:40", 10: "19:35"}
PERIOD_END = {1: "09:05", 2: "10:00", 3: "11:05", 4: "12:00", 5: "14:45",
              6: "15:40", 7: "16:45", 8: "17:40", 9: "19:25", 10: "20:00"}
WEEK_CN = {1: "周一", 2: "周二", 3: "周三", 4: "周四", 5: "周五", 6: "周六", 7: "周日"}
CARD_PALETTE = [(216,27,96),(123,31,162),(25,118,210),(0,131,143),(56,142,60),
                (239,108,0),(216,67,21),(198,40,40),(85,139,47),(57,73,171),(109,76,65)]
FONT_CANDIDATES = [r"C:\Windows\Fonts\simhei.ttf", r"C:\Windows\Fonts\msyh.ttc",
                   r"C:\Windows\Fonts\msyh.ttf", r"C:\Windows\Fonts\simsun.ttc"]

# ==================== 会话 ====================
def get_session():
    print("[>] 尝试复用已有会话...")
    s = cas_qr.load_jw_session()
    if s:
        ok, _ = cas_qr.verify_session(s)
        if ok:
            print("[✓] 会话复用成功")
            return s
        print("[!] 会话已失效")
    print("[>] 启动扫码登录（二维码将自动弹出）...")
    s, err = cas_qr.qr_login(timeout=300)   # 自动弹图片查看器
    if err:
        print(f"[X] 登录失败: {err}")
        sys.exit(1)
    print("[✓] 登录成功")
    return s

def current_xnm_xqm():
    """学年学期跟 cas_qr 保持一致（8月~次年1月=上学期）"""
    return cas_qr.current_xnm_xqm()

def fetch_kb(s, zs=None):
    """zs=None 拉整学期(kblx=2)，否则拉指定周(kblx=1)"""
    xnm, xqm = current_xnm_xqm()
    form = {"xnm": xnm, "xqm": xqm, "doType": "app", "xh": "", "gnmkdm": GNMKDM}
    form.update({"zs": str(zs), "kblx": "1"} if zs else {"kblx": "2"})
    r = s.post(KB_URL, data=form,
               headers={"Referer": JW_BASE + "/jwglxt/xtgl/index_initMenu.html?jsdm=xs"},
               timeout=20)
    if r.status_code != 200: raise RuntimeError(f"HTTP {r.status_code}")
    return r.json()

def week_of(sem_start, today=None):
    return max(1, ((today or datetime.date.today()) - sem_start).days // 7 + 1)

def derive_sem_start(data, zs):
    """用课程自带的实际上课日期反推学期第一周周一（换学期自动校正，无需改代码）"""
    for k in (data.get("kbList") or []):
        ds = str(k.get("dateDigitSeparator") or "").strip()
        try: xqj = int(k.get("xqj") or 0)
        except: xqj = 0
        if len(ds) == 10 and 1 <= xqj <= 7:
            try: d = datetime.date(int(ds[0:4]), int(ds[5:7]), int(ds[8:10]))
            except ValueError: continue
            return d - datetime.timedelta(days=xqj - 1) - datetime.timedelta(weeks=zs - 1)
    return None

# ==================== 解析 ====================
def parse_kb(data):
    out = []
    for k in (data.get("kbList") or []):
        try: xqj = int(k.get("xqj") or 0)
        except: xqj = 0
        out.append({"课程": k.get("kcmc",""), "星期": WEEK_CN.get(xqj, k.get("xqj","")),
                    "节次": k.get("jcor",""), "教室": (k.get("cdmc") or "").strip(),
                    "校区": k.get("xqmc",""), "教师": (k.get("xm") or "").strip()})
    return data.get("xsxx") or {}, out

# ==================== 图片渲染 ====================
def _wrap(draw, text, font, maxw):
    lines = []
    for seg in str(text).split("\n"):
        cur = ""
        for ch in seg:
            if draw.textlength(cur + ch, font=font) <= maxw: cur += ch
            else:
                if cur: lines.append(cur)
                cur = ch
        if cur: lines.append(cur)
    return lines or [""]

def save_kb_image(courses, zs, out_path, sem_start=SEM_START):
    from PIL import Image, ImageDraw, ImageFont
    fp = next((p for p in FONT_CANDIDATES if os.path.exists(p)), None)
    if not fp: raise RuntimeError("找不到中文字体")
    F = lambda s: ImageFont.truetype(fp, s)
    f_title, f_sub = F(27), F(14)
    f_head, f_date, f_month = F(17), F(14), F(15)
    f_per, f_time, f_course, f_info = F(16), F(12), F(16), F(13)
    day_rev = {v: k for k, v in WEEK_CN.items()}
    mp = max(PERIOD_START)
    entries = []
    for c in courses:
        d = day_rev.get(c["星期"])
        if d is None:
            m = re.search(r"[1-7]", str(c["星期"]))
            d = int(m.group(1)) if m else None
        try:
            p = str(c["节次"]).replace("节","").split("-")
            a = int(p[0]); b = int(p[1]) if len(p) > 1 else a
        except: continue
        if d and a: entries.append((d, max(1, min(a, mp)), max(a, min(b or a, mp)), c))
    cmap = {c["课程"]: CARD_PALETTE[zlib.crc32(c["课程"].encode()) % len(CARD_PALETTE)] for _, _, _, c in entries}
    mg, th, hh = 12, 52, 48
    tw, dw, rh, gap = 42, 80, 94, 3
    W = mg*2 + tw + dw*7
    H = mg + th + hh + rh*mp + mg
    monday = sem_start + datetime.timedelta(weeks=zs-1)
    img = Image.new("RGB", (W, H), (250, 250, 252))
    dr = ImageDraw.Draw(img)
    dr.text(((W - dr.textlength(f"第{zs}周课表", font=f_title))/2, mg), f"第{zs}周课表", fill=(40,40,40), font=f_title)
    sun = monday + datetime.timedelta(days=6)
    rng = f"{monday.year}/{monday.month}/{monday.day} - {sun.month}/{sun.day}"
    dr.text(((W - dr.textlength(rng, font=f_sub))/2, mg+34), rng, fill=(110,110,110), font=f_sub)
    y0, gy, gx = mg+th, mg+th+hh, mg+tw
    today = datetime.date.today()
    tc = (today - monday).days
    if 0 <= tc < 7:
        dr.rectangle([gx+tc*dw, gy, gx+(tc+1)*dw, gy+rh*mp], fill=(236,242,252))
    gc = (225,228,234)
    for i in range(8): dr.line([(gx+i*dw, gy), (gx+i*dw, gy+rh*mp)], fill=gc, width=1)
    for p in range(mp+1): dr.line([(gx, gy+p*rh), (gx+dw*7, gy+p*rh)], fill=gc, width=1)
    dr.text((mg+(tw-dr.textlength(str(monday.month), font=f_month))/2, y0+4), str(monday.month), fill=(70,70,70), font=f_month)
    dr.text((mg+(tw-dr.textlength("月", font=f_time))/2, y0+24), "月", fill=(150,150,150), font=f_time)
    for i, d in enumerate(range(1,8)):
        x = gx+i*dw; dt = monday+datetime.timedelta(days=d-1)
        dr.text((x+(dw-dr.textlength(WEEK_CN[d][1], font=f_head))/2, y0+4), WEEK_CN[d][1], fill=(70,70,70), font=f_head)
        ds = str(dt.day); cx = x+dw/2; w = dr.textlength(ds, font=f_date)
        if dt == today:
            dr.rounded_rectangle([cx-w/2-7, y0+24, cx+w/2+7, y0+44], radius=6, fill=(55,55,55)); col="white"
        else: col=(100,100,100)
        dr.text((cx-w/2, y0+26), ds, fill=col, font=f_date)
    for p in range(1, mp+1):
        y = gy+(p-1)*rh
        dr.text((mg+(tw-dr.textlength(str(p), font=f_per))/2, y+6), str(p), fill=(90,90,90), font=f_per)
        for k, t in enumerate((PERIOD_START.get(p,""), PERIOD_END.get(p,""))):
            dr.text((mg+(tw-dr.textlength(t, font=f_time))/2, y+26+k*13), t, fill=(110,110,110), font=f_time)
    for d, a, b, c in entries:
        x = gx+(d-1)*dw+gap; y = gy+(a-1)*rh+gap
        w, h = dw-gap*2, (b-a+1)*rh-gap*2
        dr.rounded_rectangle([x,y,x+w,y+h], radius=7, fill=cmap[c["课程"]])
        info = " ".join(v for v in (c["校区"], c["教室"]) if v)
        lines = [(s, f_course, 20) for s in _wrap(dr, c["课程"], f_course, w-14)]
        if info: lines += [("@"+s if i==0 else s, f_info, 16) for i,s in enumerate(_wrap(dr, info, f_info, w-14))]
        if c.get("教师"): lines += [("师:"+s if i==0 else s, f_info, 16) for i,s in enumerate(_wrap(dr, c["教师"], f_info, w-14))]
        ty, dn = y+7, 0
        for s, f, lh in lines:
            if ty+lh > y+h-3: break
            dr.text((x+7, ty), s, fill="white", font=f); ty += lh; dn += 1
    if not entries:
        dr.text(((W-dr.textlength("本周暂无课程", font=f_head))/2, gy+rh*3), "本周暂无课程", fill=(140,140,140), font=f_head)
    img.save(out_path, "JPEG", quality=95)

# ==================== main ====================
def main():
    want = int(sys.argv[1]) if len(sys.argv) > 1 else None
    s = get_session()

    sem = SEM_START
    if want:
        zs = want
        print(f"[>] 获取第{zs}周课表...")
        data = fetch_kb(s, zs)
        real = derive_sem_start(data, zs)
        if real: sem = real
    else:
        zs = week_of(SEM_START)
        print(f"[>] 按兜底起始日算当前是第{zs}周，先拉一次...")
        data = fetch_kb(s, zs)
        real = derive_sem_start(data, zs)
        if real and real != SEM_START:
            sem = real
            zs2 = week_of(sem)
            print(f"[~] 用课程日期反推学期首周一={sem}，当前应为第{zs2}周")
            if zs2 != zs:
                time.sleep(1)          # 防连续请求触发风控
                zs = zs2
                data = fetch_kb(s, zs)
        elif real:
            sem = real
        else:
            print(f"[!] 接口未给课程日期，沿用兜底起始日 {sem}")

    xsxx, courses = parse_kb(data)
    who = xsxx.get("XM","") or xsxx.get("xm","")
    print(f"[✓] {who+' ' if who else ''}第{zs}周共{len(courses)}门课")
    out = os.path.join(BASE_DIR, f"课表_第{zs}周.jpg")
    save_kb_image(courses, zs, out, sem)
    print(f"[✓] 图片已导出: {out}")
    try: os.startfile(out)
    except: pass

if __name__ == "__main__":
    main()