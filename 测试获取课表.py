# -*- coding: utf-8 -*-
r"""课表获取自检：不扫码，只验证"现有会话还能不能拿到课表数据"

顺序与正式流程一致：
  ① 复用 日志\jw_cookies.json 的教务 cookie
  ② 教务会话失效 → 用 日志\cas_session.json 的 CAS 会话静默换一份
  ③ 都失效 → 明确提示需要扫码（本脚本不弹码）

用法：python 测试获取课表.py [周次]
"""
import datetime
import json
import os
import sys

ROOT = os.path.dirname(os.path.abspath(__file__))
os.chdir(ROOT)
sys.path.insert(0, ROOT)

import requests

import cas_qr

BASE = "http://jw.gzist.edu.cn"
KB_URL = BASE + "/jwglxt/kbcx/xskbcxMobile_cxXsKb.html"
UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
COOKIE_FILE = os.path.join(ROOT, "日志", "jw_cookies.json")
SEM_START = datetime.date(2026, 8, 31)
WEEK_CN = {1: "周一", 2: "周二", 3: "周三", 4: "周四", 5: "周五", 6: "周六", 7: "周日"}


def fetch(s, xnm, xqm, zs=None):
    form = {"xnm": xnm, "xqm": xqm, "doType": "app", "xh": "", "gnmkdm": "N2154"}
    form.update({"zs": str(zs), "kblx": "1"} if zs else {"kblx": "2"})
    try:
        r = s.post(KB_URL, data=form,
                   headers={"User-Agent": UA,
                            "Referer": BASE + "/jwglxt/xtgl/index_initMenu.html?jsdm=xs"},
                   timeout=25)
    except requests.exceptions.ConnectionError as e:
        return None, "连不上 %s（域名解析或网络不通）: %s" % (BASE, str(e)[:100])
    print("    HTTP %s  %d 字节" % (r.status_code, len(r.content)))
    if r.status_code != 200:
        return None, "HTTP %s" % r.status_code
    try:
        return r.json(), ""
    except ValueError:
        return None, "返回非 JSON（会话大概率已失效）: %s" % (r.text or "")[:120]


def dump(data, zs):
    kb = data.get("kbList") or []
    xsxx = data.get("xsxx") or {}
    print("    xsxx : 姓名=%s  学号=%s" % (xsxx.get("XM", ""), xsxx.get("XH", "")))
    print("    kbList: %d 条" % len(kb))
    if not kb:
        return
    print("    ---- 前 5 条 ----")
    for k in kb[:5]:
        print("    %-4s 节次%-5s %-22s 教室%-10s 周次%-8s %s"
              % (WEEK_CN.get(int(k.get("xqj") or 0), "?"), k.get("jcor", ""),
                 k.get("kcmc", ""), (k.get("cdmc") or "").strip(),
                 k.get("zcd", ""), (k.get("xm") or "").strip()))
    # 用带日期的课反推学期首周一，验证当前周
    for k in kb:
        ds = (k.get("dateDigitSeparator") or "").strip()
        try:
            xqj = int(k.get("xqj") or 0)
        except ValueError:
            xqj = 0
        if len(ds) == 10 and 1 <= xqj <= 7:
            d = datetime.date(int(ds[:4]), int(ds[5:7]), int(ds[8:10]))
            mon = d - datetime.timedelta(days=xqj - 1) - datetime.timedelta(weeks=zs - 1)
            print("    学期首周一(接口反推) = %s ；按此算今天是第 %d 周"
                  % (mon, max(1, (datetime.date.today() - mon).days // 7 + 1)))
            break


def check_dns():
    """先看教务域名能不能解析：解析到 10.x 说明只在内网可达"""
    import socket
    try:
        info = socket.getaddrinfo("jw.gzist.edu.cn", 80, socket.AF_INET)
        ips = sorted({i[4][0] for i in info})
        print("[0] DNS  jw.gzist.edu.cn -> %s" % ", ".join(ips))
        if any(ip.startswith("10.") or ip.startswith("192.168.") or ip.startswith("172.") for ip in ips):
            print("    [!] 解析到内网地址，只有连校园网/校园 VPN 才能取数据")
        return True
    except OSError as e:
        print("[0] DNS  jw.gzist.edu.cn 解析失败: %s" % e)
        print("    [!] 这台机器当前不在校园网（或没开校园 VPN），教务接口不可达；"
              "手机端在校园网/流量下是否正常才是关键")
        return False


def main():
    xnm, xqm = cas_qr.current_xnm_xqm()
    zs = int(sys.argv[1]) if len(sys.argv) > 1 else \
        max(1, (datetime.date.today() - SEM_START).days // 7 + 1)
    print("=" * 62)
    print("课表获取自检  xnm=%s xqm=%s 目标周次=%s" % (xnm, xqm, zs))
    print("=" * 62)

    check_dns()

    # ① 复用教务 cookie
    print("[1] 复用教务 cookie:", COOKIE_FILE if os.path.exists(COOKIE_FILE) else "不存在")
    if os.path.exists(COOKIE_FILE):
        with open(COOKIE_FILE, "r", encoding="utf-8") as f:
            cookies = json.load(f)
        s = requests.Session()
        s.headers.update({"User-Agent": UA})
        s.cookies.update(cookies)
        data, err = fetch(s, xnm, xqm)
        if data and ("kbList" in data or "xsxx" in data):
            print("    [OK] 教务会话有效，直接取到数据")
            dump(data, zs)
            print("\n结论：现有会话可用，无需扫码。")
            return 0
        print("    [--] 不可用: %s" % err)

    # ② 用 CAS 会话静默续期
    cas = cas_qr.load_cas_cookies()
    print("[2] 统一认证会话:", "存在 %d 个 cookie" % len(cas) if cas else "不存在")
    if cas:
        q = cas_qr.CasQrLogin()
        try:
            s2 = q.resume(cas)
            print("    [OK] 静默换到新教务会话")
            cas_qr.save_cas_cookies(q.cas_cookies())
            data, err = fetch(s2, xnm, xqm)
            if data and ("kbList" in data or "xsxx" in data):
                dump(data, zs)
                with open(COOKIE_FILE, "w", encoding="utf-8") as f:
                    json.dump({c.name: c.value for c in s2.cookies}, f, indent=2)
                print("\n结论：靠统一认证会话续期成功，已回写 jw_cookies.json。")
                return 0
            print("    [--] 续期后仍取不到: %s" % err)
        except Exception as e:
            print("    [--] 续期失败: %s" % e)

    print("\n结论：两条会话都失效，需要扫码（python 一键课表.py 或双击 启动.bat）。")
    return 1


if __name__ == "__main__":
    sys.exit(main())
