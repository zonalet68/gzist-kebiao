# -*- coding: utf-8 -*-
"""CAS 企业微信扫码登录 - 适配广州理工学院教务系统
供 一键课表.py / 教务课表.py 调用
"""
import json, os, re, socket, struct, sys, time, base64, requests

CAS = "https://ids.gzist.edu.cn/lyuapServer"
JW_BASE = "https://jw.gzist.edu.cn"
SERVICE = JW_BASE + "/sso/lyiotlogin"
KEEP_COOKIES = ("JSESSIONID", "route", "_WEU")

DESKTOP_UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
              "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")

# ---------------- DNS 兜底 ----------------
_DNS_SERVERS = ("223.5.5.5", "119.29.29.29", "114.114.114.114")
_dns_cache = {}

def _dns_skip_name(data, p):
    while p < len(data):
        n = data[p]
        if n == 0: return p + 1
        if n & 0xC0 == 0xC0: return p + 2
        p += n + 1
    return p

def _dns_parse_a(data):
    if len(data) < 12: return ""
    qd, an = struct.unpack("!HH", data[4:8])
    p = 12
    for _ in range(qd): p = _dns_skip_name(data, p) + 4
    for _ in range(an):
        p = _dns_skip_name(data, p)
        if p + 10 > len(data): return ""
        rtype, _, _, rdlen = struct.unpack("!HHIH", data[p:p+10])
        p += 10
        if rtype == 1 and rdlen == 4 and p + 4 <= len(data):
            return ".".join(str(b) for b in data[p:p+4])
        p += rdlen
    return ""

def resolve_a(host, timeout=1.2):
    if not host: return ""
    hit = _dns_cache.get(host)
    if hit and time.time() - hit[1] < 600: return hit[0]
    qid = int(time.time() * 1000) & 0x7FFF
    q = struct.pack("!HHHHHH", qid, 0x0100, 1, 0, 0, 0)
    try:
        for label in host.split("."): q += bytes([len(label)]) + label.encode("ascii")
        q += b"\x00" + struct.pack("!HH", 1, 1)
    except: return ""
    for srv in _DNS_SERVERS:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.settimeout(timeout)
        try:
            s.sendto(q, (srv, 53))
            data, _ = s.recvfrom(1500)
        except: continue
        finally: s.close()
        if len(data) >= 12 and struct.unpack("!H", data[:2])[0] == qid:
            ip = _dns_parse_a(data)
            if ip: _dns_cache[host] = (ip, time.time()); return ip
    return ""

def install_dns_fallback(suffixes=(".gzist.edu.cn",)):
    if getattr(socket, "_gzist_dns_patched", False): return
    orig = socket.getaddrinfo
    def patched(host, port, *args, **kwargs):
        if isinstance(host, str) and host.endswith(suffixes):
            ip = resolve_a(host)
            if ip: return orig(ip, port, *args, **kwargs)
        return orig(host, port, *args, **kwargs)
    socket.getaddrinfo = patched
    socket._gzist_dns_patched = True

install_dns_fallback()

# ---------------- 工具 ----------------
class CasError(RuntimeError): pass

def _local_ip():
    for url in ("https://ifconfig.me/ip", "https://api.ipify.org"):
        try:
            ip = requests.get(url, timeout=4, headers={"User-Agent": DESKTOP_UA}).text.strip()
            if re.fullmatch(r"\d{1,3}(\.\d{1,3}){3}", ip or ""): return ip
        except: continue
    return "127.0.0.1"

def raw_rsa_hex(text, modulus, exponent=65537, chunk=None):
    n = int(modulus)
    size = chunk or ((n.bit_length() + 7) // 8)
    data = text.encode("utf-8")
    blocks = []
    for i in range(0, len(data), size):
        part = data[i:i+size]
        c = pow(int.from_bytes(part, "little"), exponent, n)
        blocks.append("%0*x" % (size * 2, c))
    return " ".join(blocks)

# ---------------- 扫码登录类 ----------------
class CasQrLogin:
    QR_TTL = 300
    POLL_INTERVAL = 2

    def __init__(self, timeout=25, ua=DESKTOP_UA):
        self.timeout = timeout
        self.s = requests.Session()
        self.s.headers.update({
            "User-Agent": ua,
            "Accept": "application/json, text/plain, */*",
            "X-Forwarded-For": _local_ip(),
            "X-Requested-With": "XMLHttpRequest",
            "Origin": "https://ids.gzist.edu.cn",
            "Referer": CAS + "/login?service=" + requests.utils.quote(SERVICE, safe=""),
        })
        self._modulus = None
        self.service = SERVICE
        self._cas_cookies = {}

    def _json(self, resp, what):
        try: j = resp.json()
        except: raise CasError("%s 返回非JSON: HTTP %s" % (what, resp.status_code))
        meta = j.get("meta") or {}
        if meta and meta.get("success") is False: raise CasError(meta.get("message") or "%s 失败" % what)
        if not meta and j.get("success") is False: raise CasError(j.get("msg") or "%s 失败" % what)
        return j

    def crypto_key(self):
        if self._modulus: return self._modulus, 65537
        j = self._json(self.s.get(CAS + "/common/crypto/public/query", timeout=self.timeout), "获取公钥")
        d = j.get("data") or {}
        mod = d.get("cryptoModulus")
        if not mod: raise CasError("公钥下发不完整")
        self._modulus = str(mod)
        return self._modulus, 65537

    def encrypt(self, text):
        mod, exp = self.crypto_key()
        return raw_rsa_hex(text, mod, exp)

    def token_headers(self):
        hdrs = {"loginToken": "loginToken"}
        try: hdrs["loginUserToken"] = self.encrypt("lyasp%d" % int(time.time()*1000))
        except: pass
        return hdrs

    def full_sso_url(self):
        return CAS + "/login?service=" + requests.utils.quote(self.service, safe="")

    def authorize(self, full_sso_url=None):
        body = {"accessAppLoginUrl": self.service, "fullSsoUrl": full_sso_url or self.full_sso_url()}
        return self._json(self.s.post(CAS + "/sso/cas/authorize", json=body, headers=self.token_headers(), timeout=self.timeout), "应用授权")

    def _remember_session(self, j):
        d = j.get("data") or {}
        if not isinstance(d, dict): return
        sid = d.get("sessionId")
        if sid:
            for path in ("/", "/lyuapServer"):
                self.s.cookies.set("SSO_SESSION", sid, domain="ids.gzist.edu.cn", path=path)
        self._cas_cookies = {k: v for k, v in self.s.cookies.get_dict().items()}

    def session_from_ticket(self, ticket):
        text = str(ticket).strip()
        m = re.search(r"[?&](?:ticket|code)=([^&#]+)", text)
        t = requests.utils.unquote(m.group(1)) if m else text
        s = requests.Session()
        s.headers.update({"User-Agent": DESKTOP_UA, "Accept": "*/*"})
        r = s.get(self.service + "?ticket=" + t, timeout=self.timeout, allow_redirects=True)
        if r.status_code != 200: raise CasError("换教务session失败: HTTP %s" % r.status_code)
        keep = {k: v for k, v in s.cookies.get_dict().items() if k in KEEP_COOKIES}
        if not keep: raise CasError("换教务session失败: 没拿到JSESSIONID")
        return keep

    def cas_cookies(self):
        return self._cas_cookies if self._cas_cookies else {k: v for k, v in self.s.cookies.get_dict().items()}

    # ---------------- 扫码 ----------------
    def qr_gen(self):
        full = self.full_sso_url()
        body = {"businessType": "scanLogin", "platformType": "weChatCp", "fullSsoUrl": full}
        j = self._json(self.s.post(CAS + "/third/oauth/qrcode/gen", json=body, headers=self.token_headers(), timeout=self.timeout), "生成扫码二维码")
        d = j.get("data") or {}
        trace_id = str(d.get("traceId") or "")
        img = str(d.get("qrcodeImgBase64") or "")
        if not trace_id or not img: raise CasError("二维码下发不完整")
        if img.startswith("data:"): img = img.split(",", 1)[-1]
        return trace_id, base64.b64decode(img)

    def qr_poll(self, trace_id):
        body = {"traceId": trace_id}
        try:
            r = self.s.post(CAS + "/third/oauth/qrcode/check", json=body, headers=self.token_headers(), timeout=self.timeout)
            j = r.json()
        except Exception as e:
            return "pending", {"resultDesc": "轮询异常: %s" % e}
        d = j.get("data") or {}
        if not d:
            meta = j.get("meta") or {}
            return "pending", {"resultDesc": meta.get("message") or ""}
        rt = str(d.get("resultType") or "")
        if rt in ("success", "tempPwdLogin") or d.get("tempPwd"):
            return "ok", d
        if rt == "fail":
            return "fail", d
        return "pending", d

    def login_temp_pwd(self, temp_pwd):
        j = self._json(self.s.post(CAS + "/sso/auth/login", json={"credential": temp_pwd, "loginType": "tempPwd"}, headers=self.token_headers(), timeout=self.timeout), "临时密码登录")
        self._remember_session(j)
        return j

    def qr_login(self, deliver=None, timeout=300, log=print):
        end = time.time() + timeout
        last_desc = ""
        while time.time() < end:
            trace_id, png = self.qr_gen()
            ttl = int(min(self.QR_TTL, max(60, end - time.time())))
            if deliver:
                deliver(png, ttl, trace_id)
            log("  [>] 请用企业微信扫描二维码(剩余等待 %d 秒)..." % ttl)
            data = None
            deadline = time.time() + ttl
            while time.time() < deadline:
                state, d = self.qr_poll(trace_id)
                if state == "ok":
                    data = d
                    break
                if state == "fail":
                    return None, "扫码失败: %s" % (d.get("resultDesc") or "二维码已失效")
                desc = str(d.get("resultDesc") or "")
                if desc and desc != last_desc:
                    last_desc = desc
                    log("  [~] %s" % desc)
                time.sleep(self.POLL_INTERVAL)
            if data is None:
                if time.time() >= end:
                    break
                log("  [~] 二维码过期, 自动换一张")
                self.s.cookies.clear()
                continue

            temp_pwd = str(data.get("tempPwd") or "")
            if not temp_pwd:
                return None, "扫码结果里没有临时密码"
            log("  [+] 扫码成功, 正在换票...")
            self.login_temp_pwd(temp_pwd)
            full = str(data.get("fullSsoUrl") or "") or self.full_sso_url()
            ad = (self.authorize(full) or {}).get("data") or {}
            code = ad.get("authorizeCode") or ""
            if not code:
                return None, "扫码后未授权: %s" % (ad.get("resultType") or ad.get("resultDesc"))
            cookies = self.session_from_ticket(code)
            return cookies, "qr"
        return None, "等待超时"

    def resume(self, cas_cookies):
        if not cas_cookies:
            raise CasError("无 CAS cookies")
        s = requests.Session()
        s.headers.update(self.s.headers)
        s.cookies.update(cas_cookies)
        body = {"accessAppLoginUrl": self.service, "fullSsoUrl": self.full_sso_url()}
        try:
            r = s.post(CAS + "/sso/cas/authorize", json=body, headers=self.token_headers(), timeout=self.timeout)
            j = r.json()
        except Exception as e:
            raise CasError("静默续期失败: %s" % e)
        ad = j.get("data") or {}
        code = ad.get("authorizeCode") or ""
        if not code:
            raise CasError("静默续期未授权: %s" % (ad.get("resultType") or ad.get("resultDesc")))
        jw_s = requests.Session()
        jw_s.headers.update({"User-Agent": DESKTOP_UA})
        r2 = jw_s.get(self.service + "?ticket=" + code, timeout=self.timeout, allow_redirects=True)
        if r2.status_code != 200:
            raise CasError("换教务session失败: HTTP %s" % r2.status_code)
        return jw_s

# ==================== 模块级对外接口（供教务课表.py调用） ====================

def verify_session(s):
    """校验教务会话是否有效"""
    try:
        from datetime import date
        t = date.today()
        if t.month >= 8: xnm, xqm = str(t.year), "3"
        elif t.month == 1: xnm, xqm = str(t.year - 1), "3"
        else: xnm, xqm = str(t.year - 1), "12"
        r = s.post(f"{JW_BASE}/jwglxt/kbcx/xskbcxMobile_cxXsKb.html",
                   data={"xnm": xnm, "xqm": xqm, "doType": "app", "kblx": "2"}, timeout=8)
        if r.status_code == 200:
            try:
                j = r.json()
                if isinstance(j, dict) and ("kbList" in j or j.get("kbList") is not None):
                    return True, ""
            except: pass
        return False, "课表接口校验失败"
    except Exception as e:
        return False, str(e)

def load_cas_cookies():
    LOG_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "日志")
    path = os.path.join(LOG_DIR, "cas_session.json")
    if not os.path.exists(path): return None
    try:
        with open(path, "r", encoding="utf-8") as f:
            return json.load(f)
    except: return None

def save_cas_cookies(cookies):
    LOG_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "日志")
    os.makedirs(LOG_DIR, exist_ok=True)
    path = os.path.join(LOG_DIR, "cas_session.json")
    try:
        with open(path, "w", encoding="utf-8") as f:
            json.dump(cookies, f, ensure_ascii=False, indent=2)
    except Exception as e:
        print(f"[!] CAS cookies 保存失败: {e}")

def load_jw_session():
    LOG_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "日志")
    path = os.path.join(LOG_DIR, "jw_cookies.json")
    if not os.path.exists(path): return None
    try:
        with open(path, "r", encoding="utf-8") as f:
            cookies = json.load(f)
        s = requests.Session()
        s.headers.update({"User-Agent": DESKTOP_UA})
        s.cookies.update(cookies)
        return s
    except: return None

def save_jw_session(s):
    LOG_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "日志")
    os.makedirs(LOG_DIR, exist_ok=True)
    cookies = {k: v for k, v in s.cookies.get_dict().items()}
    with open(os.path.join(LOG_DIR, "jw_cookies.json"), "w", encoding="utf-8") as f:
        json.dump(cookies, f, ensure_ascii=False, indent=2)

def qr_login(timeout=300, auto_open=True):
    """模块级扫码登录，返回 (requests.Session, error_msg) —— 供教务课表.py调用"""
    LOG_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "日志")
    os.makedirs(LOG_DIR, exist_ok=True)
    qr_path = os.path.join(LOG_DIR, "qr_login.png")

    def deliver(png, ttl, trace_id=""):
        with open(qr_path, "wb") as f:
            f.write(png)
        print(f"  [>] 二维码已保存: {qr_path}")
        print(f"  [>] 请用企业微信扫描（有效期 {ttl} 秒）")
        if auto_open:
            try:
                os.startfile(qr_path)   # Windows 默认图片查看器弹出
            except Exception as e:
                print(f"  [!] 无法自动打开图片: {e}")

    try:
        cli = CasQrLogin()
        cookies, how = cli.qr_login(deliver=deliver, timeout=timeout)
        if not cookies:
            return None, how
        s = requests.Session()
        s.headers.update({"User-Agent": DESKTOP_UA})
        s.cookies.update(cookies)
        save_jw_session(s)
        return s, None
    except CasError as e:
        return None, str(e)
    except Exception as e:
        return None, str(e)
