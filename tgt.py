# -*- coding: utf-8 -*-
"""
TGT 复用：用浏览器里挖到的 TGT 换 ST，再建教务会话
链路：TGT -> POST /lyuapServer/v1/tickets/{TGT} -> ST -> GET service?ticket=ST -> 教务 cookie

前置：日志/tgt.json 里有 {"tgt": "TGT-xxxxx"}
    可用 从浏览器读TGT.py 或 Console: JSON.parse(localStorage.getItem('TGC')).tgt

用法:
    python tgt.py                # 用 日志/tgt.json 里的 TGT
    python tgt.py TGT-xxxxx      # 直接传
    python tgt.py --check        # 只校验 TGT 格式，不发请求
    python tgt.py --save         # 会话建立后刷新 日志/jw_cookies.json

退出码: 0=成功  2=TGT无效/过期  3=网络或解析异常
"""
import os
import re
import sys
import json
import stat

import requests

BASE = "https://jw.gzist.edu.cn"
AUTH = "https://ids.gzist.edu.cn"
LYUAP = AUTH + "/lyuapServer"
SERVICE = "https://jw.gzist.edu.cn/sso/lyiotlogin"

ROOT_DIR = os.path.dirname(os.path.abspath(__file__)) if "__file__" in globals() else os.getcwd()
LOG_DIR = os.path.join(ROOT_DIR, "日志")
TGT_FILE = os.path.join(LOG_DIR, "tgt.json")
COOKIE_FILE = os.path.join(LOG_DIR, "jw_cookies.json")

HEADERS = {
    "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                  "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
    "Accept-Language": "zh-CN,zh;q=0.9,en;q=0.8",
}

# 教务会话校验：课表接口或首页，响应体含 kbList/xh 即视为已登录
KB_URL = BASE + "/jwglxt/kbcx/xskbcxMobile_cxXsKb.html"
INDEX_URL = BASE + "/jwglxt/xtgl/index_cxShouYe.html"


# ---------------- TGT 读写 ----------------

def load_tgt():
    """从 日志/tgt.json 读 TGT，兼容 {"tgt":...} / {"TGC":{"tgt":...}} / 裸字符串"""
    if not os.path.exists(TGT_FILE):
        return None
    try:
        with open(TGT_FILE, "r", encoding="utf-8") as f:
            d = json.load(f)
    except (OSError, json.JSONDecodeError):
        return None
    if isinstance(d, str):
        return d.strip() or None
    if isinstance(d, dict):
        if d.get("tgt"):
            return str(d["tgt"]).strip()
        tgc = d.get("TGC")
        if isinstance(tgc, dict) and tgc.get("tgt"):
            return str(tgc["tgt"]).strip()
    return None


def save_tgt(tgt, extra=None):
    os.makedirs(LOG_DIR, exist_ok=True)
    d = {"tgt": tgt}
    if extra:
        d.update(extra)
    with open(TGT_FILE, "w", encoding="utf-8") as f:
        json.dump(d, f, ensure_ascii=False, indent=2)
    try:                       # 降权：仅本人可读写（Windows 上作用有限）
        os.chmod(TGT_FILE, stat.S_IRUSR | stat.S_IWUSR)
    except OSError:
        pass
    print(f"[OK] TGT 已保存: {TGT_FILE}")


def mask(t):
    """打码：只留前 12 位，避免日志里泄漏完整凭据"""
    s = str(t or "")
    return s[:12] + "***(已打码)" if len(s) > 12 else "***"


# ---------------- 核心三步 ----------------

def get_st(session, tgt, service=SERVICE, timeout=20):
    """TGT 换 ST。返回 (st, err)
    实测形态（探针已验证）:
        POST /lyuapServer/v1/tickets/{TGT}
        body: service=...&loginToken=loginToken
        成功 -> 200 text/plain，body 即 ST（ST-xxxxx）
        失败 -> "TGT :xxx已失效" / 500 系统内部错误
    """
    url = f"{LYUAP}/v1/tickets/{tgt}"
    try:
        r = session.post(
            url,
            data={"service": service, "loginToken": "loginToken"},
            headers={**HEADERS,
                     "Content-Type": "application/x-www-form-urlencoded",
                     "Referer": AUTH + "/cas2/"},
            allow_redirects=False,
            timeout=timeout,
        )
    except requests.RequestException as e:
        return None, f"网络异常: {e}"

    body = (r.text or "").strip()
    ct = r.headers.get("Content-Type", "")

    if r.status_code in (200, 201):
        # 成功通常是 text/plain 的 ST；但 SPA 兜底会回 HTML
        if "html" in ct.lower() or body.startswith("<!DOCTYPE"):
            return None, f"返回 HTML（端点可能被 SPA 兜底，状态码 {r.status_code}）"
        st = body.strip('"').strip()
        if re.match(r"^(ST|TGT)-\S+", st) and len(st) > 8:
            return st, None
        return None, f"响应不是 ST（{r.status_code} {ct}）: {body[:120]}"

    if r.status_code in (400, 401, 403, 404, 410):
        return None, f"TGT 无效或端点不存在（{r.status_code}）: {body[:120]}"
    if r.status_code == 500:
        return None, f"服务端 500: {body[:120]}"
    return None, f"未预期响应（{r.status_code} {ct}）: {body[:120]}"


def consume_st(session, service, st, timeout=20):
    """拿 ST 回业务系统换会话 cookie。返回 (ok, info)"""
    sep = "&" if ("?" in service or "&" in service) else "?"
    url = f"{service}{sep}ticket={st}"
    try:
        r = session.get(url, headers={**HEADERS, "Referer": AUTH},
                        allow_redirects=True, timeout=timeout)
    except requests.RequestException as e:
        return False, f"网络异常: {e}"
    return True, {"status": r.status_code, "final": r.url,
                  "cookies": [c.name for c in session.cookies]}


def check_session(session, timeout=20):
    """教务会话是否真的可用：查课表接口能否拿到 kbList/xsxx"""
    try:
        r = session.post(KB_URL,
                         data={"xnm": "", "xqm": "", "kblx": "2",
                               "doType": "app", "xh": ""},
                         headers={**HEADERS, "Referer": BASE + "/jwglxt/"},
                         allow_redirects=False, timeout=timeout)
    except requests.RequestException as e:
        return False, f"课表接口异常: {e}"
    if r.status_code in (301, 302, 303):
        return False, f"被重定向到 {r.headers.get('Location', '?')}（会话无效）"
    try:
        d = r.json()
    except ValueError:
        return False, f"返回非 JSON（{r.status_code}），可能被踢回登录页"
    if isinstance(d, dict) and ("kbList" in d or "xsxx" in d):
        return True, d
    return False, f"JSON 无 kbList/xsxx: {str(d)[:160]}"


def save_cookies(session):
    os.makedirs(LOG_DIR, exist_ok=True)
    cookies = {c.name: c.value for c in session.cookies}
    with open(COOKIE_FILE, "w", encoding="utf-8") as f:
        json.dump(cookies, f, ensure_ascii=False, indent=2)
    try:
        os.chmod(COOKIE_FILE, stat.S_IRUSR | stat.S_IWUSR)
    except OSError:
        pass
    print(f"[OK] 会话 Cookie 已保存: {COOKIE_FILE}（{len(cookies)} 条）")
    return cookies


# ---------------- 一条龙 ----------------

def login_with_tgt(tgt=None, service=SERVICE, do_save=True):
    """TGT -> ST -> 教务会话。返回 (session|None, msg)"""
    tgt = tgt or load_tgt()
    if not tgt:
        return None, "没有 TGT。先跑 从浏览器读TGT.py，或 Console 执行 JSON.parse(localStorage.getItem('TGC')).tgt"
    if not re.match(r"^TGT-", tgt):
        return None, f"TGT 格式不对（应以 TGT- 开头）: {mask(tgt)}"

    s = requests.Session()
    s.headers.update(HEADERS)
    print(f"[*] 使用 TGT: {mask(tgt)}")

    st, err = get_st(s, tgt, service)
    if not st:
        return None, f"换 ST 失败: {err}"
    print(f"[OK] 拿到 ST: {st[:28]}...")

    ok, info = consume_st(s, service, st)
    if not ok:
        return None, f"消费 ST 失败: {info}"
    print(f"[*] 消费 ST: {info.get('status')} -> {str(info.get('final'))[:90]}")
    print(f"[*] cookie: {info.get('cookies')}")

    ok2, info2 = check_session(s)
    if not ok2:
        return None, f"ST 换到但教务会话无效: {info2}"
    xsxx = info2.get("xsxx", {}) if isinstance(info2, dict) else {}
    who = xsxx.get("xm") or xsxx.get("xh") or ""
    print(f"[OK] 教务会话已建立{'（' + str(who) + '）' if who else ''}")

    if do_save:
        save_cookies(s)
    return s, "ok"


def build_get_session():
    """三层降级：cookie 复用 -> TGT -> 完整登录（修复版.cas_login）"""
    # 1) cookie
    if os.path.exists(COOKIE_FILE):
        try:
            import requests as _r
            s = _r.Session()
            s.headers.update(HEADERS)
            with open(COOKIE_FILE, "r", encoding="utf-8") as f:
                s.cookies.update(json.load(f))
            ok, _ = check_session(s)
            if ok:
                print("[OK] 复用已保存的教务 cookie")
                return s
            print("[*] cookie 已失效，尝试 TGT")
        except Exception:
            pass
    # 2) TGT
    s, msg = login_with_tgt()
    if s:
        return s
    print(f"[!] TGT 不可用: {msg}")
    # 3) 完整登录
    try:
        import importlib
        mod = importlib.import_module("修复版")
        print("[*] 回落完整登录（密码+验证码）…")
        s2 = mod.cas_login()
        if s2:
            save_cookies(s2)
        return s2
    except Exception as e:
        print(f"[!] 完整登录不可用: {e}")
    return None


# ---------------- 自检 ----------------

def _self_test():
    print("── 离线自检（不发请求）──")
    ok = True
    n = int("00b5eeb166e069920e80bebd1fea4829d3d1f3216f2aabe79b6c47a3c18dcee5"
            "fd22c2e7ac519cab59198ece036dcf289ea8201e2a0b9ded307f8fb704136eae"
            "b670286f5ad44e691005ba9ea5af04ada5367cd724b5a26fdb5120cc95b64316"
            "04bd219c6b7d83a6f8f24b43918ea988a76f93c333aa5a20991493d4eb1117e7b1", 16)
    print(f"  公钥模数: {n.bit_length()} bit, 尾号 {hex(n)[-8:]}")
    ok &= n.bit_length() == 1024

    sep = "&" if "?" in SERVICE else "?"
    print(f"  ST 回调 URL: {SERVICE}{sep}ticket=ST-XXXX")
    ok &= "?" in SERVICE

    t = load_tgt()
    print(f"  本地 TGT: {mask(t) if t else '（无，先跑 从浏览器读TGT.py）'}")
    print(f"  cookie : {'有' if os.path.exists(COOKIE_FILE) else '无'}")
    print(f"  TGT 格式校验: {'通过' if t and re.match(r'^TGT-', t) else '跳过/不通过'}")
    print("── 自检", "OK ──" if ok else "有告警 ──")
    return 0 if ok else 1


# ---------------- CLI ----------------

def main():
    args = sys.argv[1:]
    if "--check" in args:
        t = load_tgt()
        print(f"TGT: {mask(t) if t else '（无）'}")
        if t:
            print("格式:", "OK" if re.match(r"^TGT-", t) else "异常（应以 TGT- 开头）")
            print("长度:", len(t))
        return 0 if t else 2
    if "--test" in args:
        return _self_test()

    tgt = next((a for a in args if a.startswith("TGT-")), None)
    do_save = "--save" in args or True     # 默认落盘，省一步

    s, msg = login_with_tgt(tgt=tgt, do_save=do_save)
    if s is None:
        print(f"\n[X] {msg}")
        print("\n排查顺序：")
        print("  1. TGT 过期 → 浏览器重新登录，再跑 从浏览器读TGT.py")
        print("  2. 端点变动 → python tgt_probe.py 重探 /v1/tickets")
        print("  3. 直接回落完整登录 → python 修复版.py")
        return 2 if "失效" in msg or "无效" in msg else 3

    print("\n[NEXT] python 修复版.py     # 拉课表")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        print("\n[*] 已取消")
        sys.exit(3)
    except Exception:
        import traceback
        traceback.print_exc()
        sys.exit(3)
