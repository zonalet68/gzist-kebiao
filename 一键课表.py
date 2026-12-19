# -*- coding: utf-8 -*-
"""
一键课表：企业微信扫码登录 → 教务会话 → 课表（两层降级）
================================================

链路（2026-12-16 CAS 升级后：旧 v1/tickets / TGT 换 ST 全部失效，账密必触发短信）：

    [1] 日志/jw_cookies.json  cookie 复用            —— 最省，日常都在这一层
    [2] cas_qr.qr_login()     企业微信扫码登录        —— cookie 失效时弹二维码，手机扫一下
    [3] POST /jwglxt/kbcx/xskbcxMobile_cxXsKb.html   拉课表
    [4] save_kb_image()                              渲染 JPG

用法：
    python 一键课表.py              当前周（自动推断+校正）
    python 一键课表.py 8            指定第 8 周
    python 一键课表.py --test       离线自检（不联网、不碰账号）
    python 一键课表.py --login      忽略已存 cookie，强制扫码登录
    python 一键课表.py --no-img     只打印课表，不出图

依赖：pip install requests Pillow（出图需要）
"""
import os, re, sys, json, time, datetime, argparse

import requests
from requests.adapters import HTTPAdapter

import cas_qr

# ==================== 基础配置 ====================

BASE = "https://jw.gzist.edu.cn"
AUTH = "https://ids.gzist.edu.cn/lyuapServer"
SERVICE = "https://jw.gzist.edu.cn/sso/lyiotlogin"
GNMKDM = "N2154"                      # 课表功能菜单代码，缺了会被当非法请求

ROOT_DIR = os.path.dirname(os.path.abspath(__file__)) if not getattr(sys, 'frozen', False) \
    else os.path.dirname(sys.executable)
LOG_DIR = os.path.join(ROOT_DIR, "日志")
os.makedirs(LOG_DIR, exist_ok=True)

COOKIE_FILE = os.path.join(LOG_DIR, "jw_cookies.json")

UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
HEADERS = {"User-Agent": UA, "Accept-Language": "zh-CN,zh;q=0.9,en;q=0.8"}

# 学期起始日（周一）。仅在教务接口反推失败时用；换学期建议核对校历
SEM_START = datetime.date(2026, 8, 31)

PERIOD_START = {1: "08:20", 2: "09:15", 3: "10:20", 4: "11:15",
                5: "14:00", 6: "14:55", 7: "16:00", 8: "16:55", 9: "18:40"}
PERIOD_END = {1: "09:05", 2: "10:00", 3: "11:05", 4: "12:00",
              5: "14:45", 6: "15:40", 7: "16:45", 8: "17:40", 9: "20:00"}

WEEK_CN = {1: "周一", 2: "周二", 3: "周三", 4: "周四", 5: "周五", 6: "周六", 7: "周日"}


def new_session():
    s = requests.Session()
    s.headers.update(HEADERS)
    s.mount("https://", HTTPAdapter(max_retries=0))
    return s


# ==================== 会话校验 ====================

def _kb_url():
    return f"{BASE}/jwglxt/kbcx/xskbcxMobile_cxXsKb.html"


def verify_session(s, verbose=True):
    """会话校验交给 cas_qr（课表接口 + 真实学年学期，空值服务端会回 null）"""
    ok, reason = cas_qr.verify_session(s)
    if verbose:
        print("[OK] 会话校验通过（课表接口 kbList）" if ok else f"[--] 会话校验未通过: {reason}")
    return ok


# ==================== L1：cookie 复用 ====================

def try_cookie(s):
    if not os.path.exists(COOKIE_FILE):
        return False
    try:
        with open(COOKIE_FILE, "r", encoding="utf-8") as f:
            cookies = json.load(f)
        if not isinstance(cookies, dict) or not cookies:
            return False
        s.cookies.clear()
        for k, v in cookies.items():
            if k == "_path":
                continue
            try:
                s.cookies.set(k, str(v), domain="jw.gzist.edu.cn", path="/")
            except Exception:
                pass
        if verify_session(s, verbose=False):
            print("[OK] L1 cookie 复用成功（未联网认证）")
            return True
        print("[--] L1 cookie 已失效，转企业微信扫码")
    except Exception:
        print("[--] L1 cookie 读取异常，转企业微信扫码")
    s.cookies.clear()
    return False


def save_cookies(s):
    try:
        d = {c.name: c.value for c in s.cookies}
        with open(COOKIE_FILE, "w", encoding="utf-8") as f:
            json.dump(d, f, ensure_ascii=False, indent=2)
        print(f"[OK] cookie 已保存: {COOKIE_FILE}  ({len(d)} 项)")
    except Exception as e:
        print(f"[!] cookie 保存失败: {e}")


# ==================== L2：企业微信扫码登录 ====================

def full_login():
    """cookie 失效后的登录：先静默续期（免扫码），不行再出企业微信二维码"""
    cas_cookies = cas_qr.load_cas_cookies()
    if cas_cookies:
        print("[..] 复用统一认证会话（免扫码）")
        try:
            s = cas_qr.CasQrLogin().resume(cas_cookies)
            save_cookies(s)
            return s
        except cas_qr.CasError as e:
            print(f"[--] 复用失败（{e}），改扫码登录")
    print("[..] 企业微信扫码登录（弹出的二维码用手机企业微信扫）")
    cli = cas_qr.CasQrLogin()
    s, err = cli.qr_login()
    if s is None:
        print(f"[X] 扫码登录失败: {err}")
        return None
    if not verify_session(s, verbose=False):
        print("[X] 换到的教务会话不可用")
        return None
    cas_qr.save_cas_cookies(cli.cas_cookies())   # 留一份，下次免扫码
    save_cookies(s)
    return s


# ==================== 会话总入口（cookie → 扫码） ====================

def get_session(force_login=False):
    if force_login:
        return full_login()
    s = new_session()
    if try_cookie(s):
        return s
    return full_login()


# ==================== 课表 ====================

def current_xnm_xqm():
    t = datetime.date.today()
    if t.month >= 8:
        return str(t.year), "3"
    if t.month == 1:
        return str(t.year - 1), "3"
    return str(t.year - 1), "12"


XNM, XQM = current_xnm_xqm()


def fetch_kb(s, zs=None):
    form = {"xnm": XNM, "xqm": XQM, "doType": "app", "xh": "", "gnmkdm": GNMKDM}
    form.update({"zs": str(zs), "kblx": "1"} if zs else {"kblx": "2"})
    r = s.post(_kb_url(), data=form,
               headers={"Referer": f"{BASE}/jwglxt/xtgl/index_initMenu.html?jsdm=xs"},
               timeout=25)
    if r.status_code != 200:
        raise RuntimeError(f"课表接口返回 {r.status_code}")
    try:
        return r.json()
    except Exception:
        raise RuntimeError("课表接口返回非 JSON（会话可能已失效，删掉 日志/jw_cookies.json 重试）")


def current_week(sem_start=None):
    base = sem_start or SEM_START
    return max(1, (datetime.date.today() - base).days // 7 + 1)


def derive_sem_start(kb_data, zs):
    for k in (kb_data.get("kbList") or []):
        ds = (k.get("dateDigitSeparator") or "").strip()
        try:
            xqj = int(k.get("xqj") or 0)
        except (TypeError, ValueError):
            xqj = 0
        if len(ds) == 10 and 1 <= xqj <= 7:
            try:
                d = datetime.date(int(ds[0:4]), int(ds[5:7]), int(ds[8:10]))
            except ValueError:
                continue
            return (d - datetime.timedelta(days=xqj - 1)) - datetime.timedelta(weeks=zs - 1)
    return None


def period_time(jcor):
    try:
        p = str(jcor).replace("节", "").split("-")
        a = int(p[0]); b = int(p[1]) if len(p) > 1 else a
        s, e = PERIOD_START.get(a, ""), PERIOD_END.get(b, "")
        return f"{s}-{e}" if s and e else ""
    except (ValueError, IndexError):
        return ""


def parse_kb(data):
    kb = data.get("kbList") or []
    xsxx = data.get("xsxx") or {}
    out = []
    for k in kb:
        try:
            xqj = int(k.get("xqj") or 0)
        except (TypeError, ValueError):
            xqj = 0
        out.append({"课程": k.get("kcmc", ""), "课程代码": k.get("kch", ""),
                    "学分": k.get("xf", ""), "星期": WEEK_CN.get(xqj, k.get("xqj", "")),
                    "节次": k.get("jcor", ""), "周次": k.get("zcd", ""),
                    "教室": (k.get("cdmc") or "").strip(), "校区": k.get("xqmc", ""),
                    "教师": (k.get("xm") or "").strip(),
                    "课程类型": k.get("kcxzmc", "")})
    return xsxx, out


# ==================== 渲染（独立函数，缺 PIL 不影响拉数据） ====================

CARD_PALETTE = [(216, 27, 96), (123, 31, 162), (25, 118, 210), (0, 131, 143),
                (56, 142, 60), (239, 108, 0), (216, 67, 21), (198, 40, 40),
                (85, 139, 47), (57, 73, 171), (109, 76, 65)]

FONT_CANDIDATES = [r"C:\Windows\Fonts\simhei.ttf", r"C:\Windows\Fonts\msyh.ttc",
                   r"C:\Windows\Fonts\msyh.ttf", r"C:\Windows\Fonts\simsun.ttc",
                   "/usr/share/fonts/truetype/wqy/wqy-microhei.ttc",
                   "/System/Library/Fonts/PingFang.ttc"]


def _wrap(draw, text, font, maxw):
    lines = []
    for seg in str(text).split("\n"):
        cur = ""
        for ch in seg:
            if draw.textlength(cur + ch, font=font) <= maxw:
                cur += ch
            else:
                if cur:
                    lines.append(cur)
                cur = ch
        if cur:
            lines.append(cur)
    return lines or [""]


def save_kb_image(week_courses, zs, out_path, sem_start=None):
    from PIL import Image, ImageDraw, ImageFont
    import zlib

    fp = next((p for p in FONT_CANDIDATES if os.path.exists(p)), None)
    if fp is None:
        raise RuntimeError("找不到中文字体，跳过出图（数据已拿到）")
    F = lambda s: ImageFont.truetype(fp, s)
    f_title, f_sub = F(27), F(14)
    f_head, f_date, f_month = F(17), F(14), F(15)
    f_per, f_time, f_course, f_info = F(16), F(12), F(16), F(13)

    day_rev = {v: k for k, v in WEEK_CN.items()}

    def pj(j):
        try:
            p = str(j).replace("节", "").split("-")
            a = int(p[0]); b = int(p[1]) if len(p) > 1 else a
            return a, b
        except ValueError:
            return None, None

    mp = max(PERIOD_START)
    entries, bad = [], []
    for c in week_courses:
        d = day_rev.get(c["星期"])
        if d is None:
            m = re.search(r"[1-7]", str(c["星期"]))
            d = int(m.group(1)) if m else None
        a, b = pj(c["节次"])
        if not (d and a):
            continue
        if a > mp or (b or a) > mp:
            bad.append(f"{c['课程']}({c['节次']})")
        entries.append((d, max(1, min(a, mp)), max(a, min(b or a, mp)), c))

    if bad:
        print(f"[!] 有课程超出作息表(1~{mp}节)，卡片可能被截断: {'、'.join(bad)}")
        print("    请核对 PERIOD_START / PERIOD_END")

    days = list(range(1, 8))
    nper = mp
    cmap = {}
    for _, _, _, c in entries:
        cmap.setdefault(c["课程"],
                        CARD_PALETTE[zlib.crc32(c["课程"].encode()) % len(CARD_PALETTE)])

    mg, th, hh = 12, 52, 48
    tw, dw, rh, gap = 42, 80, 94, 3
    W = mg * 2 + tw + dw * len(days)
    H = mg + th + hh + rh * nper + mg
    monday = (sem_start or SEM_START) + datetime.timedelta(weeks=zs - 1)

    img = Image.new("RGB", (W, H), (250, 250, 252))
    dr = ImageDraw.Draw(img)
    dr.text(((W - dr.textlength(f"第{zs}周课表", font=f_title)) / 2, mg),
            f"第{zs}周课表", fill=(40, 40, 40), font=f_title)
    sun = monday + datetime.timedelta(days=6)
    rng = f"{monday.year}/{monday.month}/{monday.day} - " + \
          (f"{sun.year}/" if sun.year != monday.year else "") + f"{sun.month}/{sun.day}"
    dr.text(((W - dr.textlength(rng, font=f_sub)) / 2, mg + 34), rng,
            fill=(110, 110, 110), font=f_sub)

    y0, gy, gx = mg + th, mg + th + hh, mg + tw
    today = datetime.date.today()
    tc = (today - monday).days
    if 0 <= tc < 7:
        dr.rectangle([gx + tc * dw, gy, gx + (tc + 1) * dw, gy + rh * nper],
                     fill=(236, 242, 252))
    gc = (225, 228, 234)
    for i in range(len(days) + 1):
        x = gx + i * dw
        dr.line([(x, gy), (x, gy + rh * nper)], fill=gc, width=1)
    for p in range(nper + 1):
        y = gy + p * rh
        dr.line([(gx, y), (gx + dw * len(days), y)], fill=gc, width=1)

    dr.text((mg + (tw - dr.textlength(str(monday.month), font=f_month)) / 2, y0 + 4),
            str(monday.month), fill=(70, 70, 70), font=f_month)
    dr.text((mg + (tw - dr.textlength("月", font=f_time)) / 2, y0 + 24), "月",
            fill=(150, 150, 150), font=f_time)

    for i, d in enumerate(days):
        x = gx + i * dw
        dt = monday + datetime.timedelta(days=d - 1)
        ch = WEEK_CN[d][1]
        dr.text((x + (dw - dr.textlength(ch, font=f_head)) / 2, y0 + 4), ch,
                fill=(70, 70, 70), font=f_head)
        ds, cx = str(dt.day), x + dw / 2
        w = dr.textlength(ds, font=f_date)
        if dt == today:
            dr.rounded_rectangle([cx - w / 2 - 7, y0 + 24, cx + w / 2 + 7, y0 + 44],
                                 radius=6, fill=(55, 55, 55))
            col = "white"
        else:
            col = (100, 100, 100)
        dr.text((cx - w / 2, y0 + 26), ds, fill=col, font=f_date)

    for p in range(1, nper + 1):
        y = gy + (p - 1) * rh
        dr.text((mg + (tw - dr.textlength(str(p), font=f_per)) / 2, y + 6), str(p),
                fill=(90, 90, 90), font=f_per)
        for k, t in enumerate((PERIOD_START.get(p, ""), PERIOD_END.get(p, ""))):
            dr.text((mg + (tw - dr.textlength(t, font=f_time)) / 2, y + 26 + k * 13), t,
                    fill=(110, 110, 110), font=f_time)

    for d, a, b, c in entries:
        x = gx + (d - 1) * dw + gap
        y = gy + (a - 1) * rh + gap
        w, h = dw - gap * 2, (b - a + 1) * rh - gap * 2
        dr.rounded_rectangle([x, y, x + w, y + h], radius=7, fill=cmap[c["课程"]])
        info = " ".join(v for v in (c["校区"], c["教室"]) if v)
        lines = [(s, f_course, 20) for s in _wrap(dr, c["课程"], f_course, w - 14)]
        if info:
            lines += [("@" + s if i == 0 else s, f_info, 16)
                      for i, s in enumerate(_wrap(dr, info, f_info, w - 14))]
        if c.get("教师"):
            lines += [("师:" + s if i == 0 else s, f_info, 16)
                      for i, s in enumerate(_wrap(dr, c["教师"], f_info, w - 14))]
        ty, dn = y + 7, 0
        for s, f, lh in lines:
            if ty + lh > y + h - 3:
                if dn:
                    dr.text((x + 7, ty - lh), "…", fill="white", font=f)
                break
            dr.text((x + 7, ty), s, fill="white", font=f)
            ty += lh
            dn += 1

    if not entries:
        t = "本周暂无课程"
        dr.text(((W - dr.textlength(t, font=f_head)) / 2, gy + rh * 3), t,
                fill=(140, 140, 140), font=f_head)

    img.save(out_path, "JPEG", quality=95)
    return out_path


# ==================== 离线自检 ====================

def self_test():
    print("=" * 66)
    print("离线自检（不联网、不碰账号）")
    print("=" * 66)
    ok = True
    try:
        # 扫码登录的 RSA 只用来生成 loginUserToken，公钥由 CAS 动态下发
        hexs = cas_qr.raw_rsa_hex("lyasp%d" % int(time.time() * 1000),
                                  "00b5eeb166e069920e80bebd1fea4829d3d1f3216f2aabe79b6c47a3c18dcee5"
                                  "fd22c2e7ac519cab59198ece036dcf289ea8201e2a0b9ded307f8fb704136eae"
                                  "b670286f5ad44e691005ba9ea5af04ada5367cd724b5a26fdb5120cc95b64316"
                                  "04bd219c6b7d83a6f8f24b43918ea988a76f93c333aa5a20991493d4eb1117e7b1")
        print(f"[{'OK' if len(hexs) == 256 else 'X'}] 裸 RSA(1024bit) 输出 {len(hexs)} 字符")
        ok &= len(hexs) == 256
    except Exception as e:
        ok = False
        print(f"[X] 加密自检失败: {e}")

    print(f"[--] 学期推断: {XNM} 学年 {'第1学期' if XQM == '3' else '第2学期'}")
    print(f"[--] 当前周(按 SEM_START={SEM_START}): 第{current_week()}周")
    print(f"[--] cookie : {'存在' if os.path.exists(COOKIE_FILE) else '无'}")
    print(f"[--] CAS={AUTH}  教务={BASE}  gnmkdm={GNMKDM}")

    demo = {"kbList": [
        {"kcmc": "模拟电子技术", "xqj": 3, "jcor": "3-4", "cdmc": "6-502",
         "xm": "刘洪铭", "kch": "A123", "xf": "3.5", "xqmc": "", "zcd": "1-16周"},
        {"kcmc": "体育Ⅲ（羽毛球）", "xqj": 3, "jcor": "5-6", "cdmc": "图书馆12楼",
         "xm": "于思思", "kch": "B456", "xf": "1.0", "xqmc": "", "zcd": "1-16周"},
        {"kcmc": "电机学", "xqj": 3, "jcor": "7-8", "cdmc": "7-511",
         "xm": "赖烨辉", "kch": "C789", "xf": "3.0", "xqmc": "", "zcd": "1-16周"},
    ], "xsxx": {"XM": "演示"}}
    try:
        p = save_kb_image(parse_kb(demo)[1], current_week(),
                          os.path.join(LOG_DIR, "自检样例课表.jpg"), SEM_START)
        from PIL import Image
        print(f"[OK] 出图 {Image.open(p).size} → {p}")
    except Exception as e:
        print(f"[!] 出图跳过: {e}")

    print("=" * 66)
    print("自检完成。真跑：python 一键课表.py")
    return 0 if ok else 1


# ==================== main ====================

def main():
    ap = argparse.ArgumentParser(add_help=True,
                                 description="企业微信扫码 → 教务会话 → 课表 一条龙")
    ap.add_argument("week", nargs="?", type=int, help="周次 1~22，缺省为当前周")
    ap.add_argument("--test", action="store_true", help="离线自检")
    ap.add_argument("--login", action="store_true", help="忽略已存 cookie，强制扫码登录")
    ap.add_argument("--no-img", action="store_true", help="只打印不出图")
    a = ap.parse_args()

    if a.test:
        sys.exit(self_test())

    zs = a.week
    auto = zs is None
    if auto:
        zs = max(1, min(22, current_week()))

    s = get_session(force_login=a.login)
    if s is None:
        print("\n[X] 登录失败。排查：")
        print("  1) 手机企业微信能扫码登录教务网页吗？不能就是账号本身的问题")
        print("  2) 二维码过期：重跑即可，脚本会自动换新码")
        print("  3) 仍是旧 cookie 干扰：删掉 日志/jw_cookies.json 再跑")
        sys.exit(2)

    try:
        data = fetch_kb(s, zs=zs)
    except Exception as e:
        print(f"[X] 拉课表失败: {e}")
        sys.exit(3)

    sem = derive_sem_start(data, zs)
    if sem and auto:
        z2 = current_week(sem)
        if 1 <= z2 <= 22 and z2 != zs:
            print(f"[*] 周次校正: 第{zs}周 → 第{z2}周（学期起始 {sem}）")
            time.sleep(1.5)
            try:
                d2 = fetch_kb(s, zs=z2)
                data, zs, sem = d2, z2, derive_sem_start(d2, z2) or sem
            except Exception as e:
                print(f"[!] 校正后重取失败，保留第{zs}周: {e}")
    base = sem or SEM_START
    if sem is None:
        print(f"[!] 无法从接口反推学期起始日，用兜底 {base}（若日期对不上请核对校历）")

    xsxx, courses = parse_kb(data)
    print(f"\n{'=' * 60}")
    who = " ".join(str(xsxx.get(k, "")) for k in ("XM", "XH") if xsxx.get(k))
    print(f"第{zs}周课表{('  ' + who) if who.strip() else ''}")
    print('=' * 60)
    for c in courses:
        print(f"{c['星期']:<4} {period_time(c['节次']):<14} "
              f"{c['课程']:<24} {c['教室']:<20} {c['教师']}")
    if not courses:
        print("（本周暂无课程）")

    if not a.no_img:
        out = os.path.join(ROOT_DIR, f"课表_{XNM}_{XQM}_第{zs}周.jpg")
        try:
            save_kb_image(courses, zs, out, base)
            print(f"\n[OK] 已出图: {out}")
        except Exception as e:
            print(f"\n[!] 出图失败（数据已拿到）: {e}")
    save_cookies(s)
    print("\n完成。")


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        print("\n[!] 已取消")
        sys.exit(130)
    except Exception:
        import traceback
        traceback.print_exc()
        sys.exit(1)
