# -*- coding: utf-8 -*-
"""新版统一认证（CAS release5.2，2026-12 升级）企业微信扫码登录 —— 教务版

为什么必须换：2026-12-16 学校 CAS 升级后
  - 旧 /lyuapServer/v1/tickets（TGT 换 ST）链路失效
  - 账号密码登录必触发二次验证，且只剩短信（本人手机收不到）
  - 新版企业微信扫码（third/oauth）全程不校验密码、不触发短信

链路（与查寝项目同一套协议，只把 service 换成教务）：
  POST {CAS}/third/oauth/qrcode/gen    {businessType:scanLogin, platformType:weChatCp, fullSsoUrl}
       -> {traceId, qrcodeImgBase64}
  POST {CAS}/third/oauth/qrcode/check  {traceId} -> resultType=success/tempPwdLogin + tempPwd
  POST {CAS}/sso/auth/login            {credential: tempPwd, loginType: "tempPwd"}  明文，不加密
  POST {CAS}/sso/cas/authorize         {accessAppLoginUrl, fullSsoUrl} -> authorizeCode
  GET  {BASE}/sso/lyiotlogin?ticket=<authorizeCode> -> 教务会话 cookie

用法：
    import cas_qr
    s, err = cas_qr.qr_login()        # 本地运行会弹出放大后的二维码图片

    python cas_qr.py                  # 单独测一次扫码登录
"""
import datetime
import json
import os
import re
import socket
import sys
import time

import requests

CAS = "https://ids.gzist.edu.cn/lyuapServer"
BASE = "https://jw.gzist.edu.cn"
# CAS 里登记的应用入口是 http 版（教务首页现在也是 302 到 http service）：
# 用 https 调 sso/cas/authorize 会回 resultType=unregistered
SERVICE = "http://jw.gzist.edu.cn/sso/lyiotlogin"

ROOT_DIR = os.path.dirname(os.path.abspath(__file__))
LOG_DIR = os.path.join(ROOT_DIR, "日志")
CAS_SESSION_FILE = os.path.join(LOG_DIR, "cas_session.json")

UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")

_IP_CACHE = None


class CasError(RuntimeError):
    """协议层错误：带着服务端原话，方便日志里直接看"""


def _public_ip():
    """CAS 按 X-Forwarded-For 风控：报内网地址会被直接拉黑，这里取真实出口 IP"""
    global _IP_CACHE
    if _IP_CACHE:
        return _IP_CACHE
    for url in ("https://ifconfig.me/ip", "https://api.ipify.org", "https://ipinfo.io/ip"):
        try:
            ip = requests.get(url, timeout=4, headers={"User-Agent": UA}).text.strip()
            if re.fullmatch(r"\d{1,3}(\.\d{1,3}){3}", ip or ""):
                _IP_CACHE = ip
                return ip
        except Exception:
            continue
    try:
        sk = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sk.connect(("223.5.5.5", 80))
        ip = sk.getsockname()[0]
        sk.close()
        _IP_CACHE = ip
    except Exception:
        _IP_CACHE = "127.0.0.1"
    return _IP_CACHE


def raw_rsa_hex(text, modulus, exponent=65537):
    """学校前端的 RSA：明文按 16bit 小端打包、无填充，输出 16 进制"""
    n = int(modulus)
    size = (n.bit_length() + 7) // 8
    data = str(text).encode("utf-8")
    blocks = []
    for i in range(0, len(data), size):
        c = pow(int.from_bytes(data[i:i + size], "little"), exponent, n)
        blocks.append("%0*x" % (size * 2, c))
    return " ".join(blocks)


def save_cas_cookies(cookies):
    """落盘统一认证侧 cookie（SSO_SESSION 等），下次用于静默续期"""
    if not cookies:
        return
    os.makedirs(LOG_DIR, exist_ok=True)
    try:
        with open(CAS_SESSION_FILE, "w", encoding="utf-8") as f:
            json.dump(cookies, f, ensure_ascii=False, indent=2)
    except OSError:
        pass


def load_cas_cookies():
    try:
        with open(CAS_SESSION_FILE, "r", encoding="utf-8") as f:
            d = json.load(f)
        return d if isinstance(d, dict) else {}
    except (OSError, ValueError):
        return {}


def current_xnm_xqm():
    """学年学期自动推导（8月~次年1月=上学期 3；2~7月=下学期 12）"""
    t = datetime.date.today()
    if t.month >= 8:
        return str(t.year), "3"
    if t.month == 1:
        return str(t.year - 1), "3"
    return str(t.year - 1), "12"


def verify_session(s, xnm=None, xqm=None, timeout=20):
    """教务会话是否可用：课表接口能拿到 kbList/xsxx 就算登录成功

    注意 xnm/xqm 必须给真实学年学期，传空串服务端会直接回 null。
    """
    if not xnm or not xqm:
        xnm, xqm = current_xnm_xqm()
    try:
        r = s.post(BASE + "/jwglxt/kbcx/xskbcxMobile_cxXsKb.html",
                   data={"xnm": xnm, "xqm": xqm, "kblx": "2", "doType": "app", "xh": ""},
                   allow_redirects=False, timeout=timeout)
    except requests.RequestException as e:
        return False, "课表接口异常: %s" % e
    if r.status_code in (301, 302, 303):
        return False, "被重定向（会话无效）"
    try:
        d = r.json()
    except ValueError:
        return False, "返回非 JSON（HTTP %s），会话无效" % r.status_code
    if isinstance(d, dict) and ("kbList" in d or "xsxx" in d):
        return True, ""
    return False, "课表接口无 kbList/xsxx: %s" % str(d)[:120]


def deliver_local(png, ttl, name="qr_login"):
    """本地交付二维码：落盘 + 放大到 520px 弹窗（字符版易受行高影响，扫不出）"""
    os.makedirs(LOG_DIR, exist_ok=True)
    path = os.path.join(LOG_DIR, "%s.png" % name)
    try:
        with open(path, "wb") as f:
            f.write(png)
    except OSError as e:
        print("  [!] 二维码落盘失败: %s" % e)
        return False
    big = os.path.join(LOG_DIR, "%s_big.png" % name)
    try:
        import io
        from PIL import Image
        im = Image.open(io.BytesIO(png)).convert("RGB")
        scale = max(1, 520 // max(1, im.width))
        if scale > 1:
            im = im.resize((im.width * scale, im.height * scale), Image.NEAREST)
        im.save(big)
        print("  [>] 二维码(已放大): %s" % os.path.abspath(big))
        os.startfile(os.path.abspath(big))
        print("  [>] 请在弹出的大图上用手机企业微信扫码（%d 秒内有效）" % ttl)
        return True
    except Exception as e:
        print("  [!] 放大/弹图失败(%s)，请手动打开: %s" % (e, os.path.abspath(path)))
        try:
            os.startfile(os.path.abspath(path))
        except Exception:
            pass
        return True


class CasQrLogin:
    """一次扫码登录 = 一个 Session；二维码过期会自动换新码。"""

    QR_TTL = 300         # 服务端二维码有效期（秒）
    POLL_INTERVAL = 2    # 轮询间隔（秒）

    def __init__(self, timeout=25):
        self.timeout = timeout
        self.s = requests.Session()
        self.s.headers.update({
            "User-Agent": UA,
            "Accept": "application/json, text/plain, */*",
            "Accept-Language": "zh-CN,zh;q=0.9",
            "X-Forwarded-For": _public_ip(),
            "X-Requested-With": "XMLHttpRequest",
            "Origin": "https://ids.gzist.edu.cn",
            "Referer": CAS + "/login?service=" + requests.utils.quote(SERVICE, safe=""),
        })
        self._modulus = None
        self._exponent = 65537

    # ---------------------------------------------------------------- 基础
    def _json(self, resp, what):
        try:
            j = resp.json()
        except Exception:
            raise CasError("%s 返回非 JSON: HTTP %s %s"
                           % (what, resp.status_code, (resp.text or "")[:120]))
        meta = j.get("meta") or {}
        if meta and meta.get("success") is False:
            raise CasError(meta.get("message") or "%s 失败" % what)
        if not meta and j.get("success") is False:
            raise CasError(j.get("msg") or j.get("message") or "%s 失败" % what)
        return j

    def crypto_key(self):
        """动态 RSA 公钥（学校会轮换，每次进程取一次）"""
        if self._modulus:
            return self._modulus, self._exponent
        j = self._json(self.s.get(CAS + "/common/crypto/public/query", timeout=self.timeout),
                       "获取公钥")
        d = j.get("data") or {}
        mod, exp = d.get("cryptoModulus"), d.get("cryptoPublicExponent")
        if not mod or not exp:
            raise CasError("公钥下发不完整")
        self._modulus, self._exponent = str(mod), int(exp)
        return self._modulus, self._exponent

    def encrypt(self, text):
        mod, exp = self.crypto_key()
        return raw_rsa_hex(text, mod, exp)

    def token_headers(self):
        """新版前端每个请求都带 loginToken + loginUserToken，缺了会被当成非法请求"""
        h = {"loginToken": "loginToken"}
        try:
            h["loginUserToken"] = self.encrypt("lyasp%d" % int(time.time() * 1000))
        except CasError:
            pass
        return h

    # ---------------------------------------------------------------- 扫码
    def full_sso_url(self):
        return CAS + "/login?service=" + requests.utils.quote(SERVICE, safe="")

    def qr_gen(self):
        """出一张二维码，返回 (traceId, png 字节)"""
        body = {"businessType": "scanLogin", "platformType": "weChatCp",
                "fullSsoUrl": self.full_sso_url()}
        j = self._json(self.s.post(CAS + "/third/oauth/qrcode/gen", json=body,
                                   headers=self.token_headers(), timeout=self.timeout),
                       "生成扫码二维码")
        d = j.get("data") or {}
        trace_id = str(d.get("traceId") or "")
        img = str(d.get("qrcodeImgBase64") or "")
        if not trace_id or not img:
            raise CasError("二维码下发不完整: %s" % (d or j))
        if img.startswith("data:"):
            img = img.split(",", 1)[-1]
        import base64
        return trace_id, base64.b64decode(img)

    def qr_poll(self, trace_id):
        """轮询一次扫码结果，返回 (状态, data)，状态为 ok / fail / pending"""
        try:
            r = self.s.post(CAS + "/third/oauth/qrcode/check", json={"traceId": trace_id},
                            headers=self.token_headers(), timeout=self.timeout)
            j = r.json()
        except CasError:
            raise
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
        """临时密码换 SSO 会话：必须明文 + loginType=tempPwd（加密会被当普通密码校验）"""
        j = self._json(self.s.post(CAS + "/sso/auth/login",
                                   json={"credential": temp_pwd, "loginType": "tempPwd"},
                                   headers=self.token_headers(), timeout=self.timeout),
                       "临时密码登录")
        self._remember_session(j)
        return j

    def _remember_session(self, j):
        """不写 SSO_SESSION cookie 的话，后续 authorize 只会回 sessionExpired"""
        d = j.get("data")
        if not isinstance(d, dict):
            return
        sid = d.get("sessionId")
        if not sid:
            return
        for path in ("/", "/lyuapServer"):
            self.s.cookies.set("SSO_SESSION", sid, domain="ids.gzist.edu.cn", path=path)

    def authorize(self):
        body = {"accessAppLoginUrl": SERVICE, "fullSsoUrl": self.full_sso_url()}
        return self._json(self.s.post(CAS + "/sso/cas/authorize", json=body,
                                      headers=self.token_headers(), timeout=self.timeout),
                          "应用授权")

    # ---------------------------------------------------------------- 静默续期
    def cas_cookies(self):
        """登录后统一认证侧的 cookie（SSO_SESSION 等），用作下次续期"""
        return {c.name: c.value for c in self.s.cookies
                if (c.domain or "").endswith("ids.gzist.edu.cn")}

    def resume(self, cas_cookies):
        """用已存统一认证会话直接换新教务会话（不扫码）。

        教务会话通常比统一认证会话短命，App/脚本隔天打开大多能靠这条路直接进；
        统一认证会话也过期了才需要重新扫码。
        """
        if not cas_cookies:
            raise CasError("没有可复用的统一认证会话")
        self.s.cookies.clear()
        for k, v in cas_cookies.items():
            for path in ("/", "/lyuapServer"):
                self.s.cookies.set(k, v, domain="ids.gzist.edu.cn", path=path)
        ad = (self.authorize() or {}).get("data") or {}
        code = ad.get("authorizeCode") or ""
        if not code:
            rt = ad.get("resultType") or ""
            if rt.lower() in ("sessionexpired", "unregistered"):
                raise CasError("统一认证会话已失效，请重新扫码登录")
            raise CasError("静默续期失败(%s)" % (rt or ad.get("resultDesc") or "未知"))
        return self.session_from_ticket(code)

    # ---------------------------------------------------------------- 换教务会话
    def session_from_ticket(self, authorize_code):
        """authorizeCode 换教务业务会话，返回已登录的 requests.Session"""
        s = requests.Session()
        s.headers.update({"User-Agent": UA, "Accept": "*/*",
                          "Accept-Language": "zh-CN,zh;q=0.9"})
        r = s.get(SERVICE, params={"ticket": authorize_code},
                  headers={"Referer": "https://ids.gzist.edu.cn/"}, timeout=self.timeout)
        if r.status_code != 200:
            raise CasError("换教务会话失败: HTTP %s" % r.status_code)
        m = re.search(r";jsessionid=([A-Fa-f0-9]{16,})", r.url or "", re.I)
        if m:
            s.cookies.set("JSESSIONID", m.group(1), domain="jw.gzist.edu.cn", path="/")
        ok, reason = verify_session(s)
        if not ok:
            raise CasError("换到教务会话但不可用: %s" % reason)
        return s

    # ---------------------------------------------------------------- 一站式
    def qr_login(self, deliver=deliver_local, timeout=300, log=print):
        """扫码登录全流程，返回 (session, 错误信息)；成功时 session 已通过课表接口校验"""
        end = time.time() + timeout
        last_desc = ""
        while time.time() < end:
            trace_id, png = self.qr_gen()
            ttl = int(min(self.QR_TTL, max(1, end - time.time())))
            if deliver:
                try:
                    deliver(png, ttl)
                except Exception as e:
                    log("  [!] 二维码交付异常: %s" % e)
            log("  [>] 请用手机企业微信扫码（剩余等待 %d 秒）..." % ttl)
            data = None
            deadline = time.time() + ttl
            while time.time() < deadline:
                state, d = self.qr_poll(trace_id)
                if state == "ok":
                    data = d
                    break
                if state == "fail":
                    desc = str(d.get("resultDesc") or "")
                    if "失效" in desc or "过期" in desc:
                        break            # 服务端判定过期：换一张新码继续等
                    return None, "扫码失败: %s" % (desc or "二维码已失效")
                desc = str(d.get("resultDesc") or "")
                if desc and desc != last_desc:
                    last_desc = desc
                    log("  [~] %s" % desc)
                time.sleep(self.POLL_INTERVAL)
            if data is None:
                if time.time() >= end:
                    break
                log("  [~] 二维码过期，自动换一张")
                self.s.cookies.clear()
                continue

            temp_pwd = str(data.get("tempPwd") or "")
            if not temp_pwd:
                return None, "扫码结果里没有临时密码: %s" % data
            log("  [+] 扫码成功，正在用临时密码换票 ...")
            try:
                j = self.login_temp_pwd(temp_pwd)
            except CasError as e:
                # 临时密码是短时一次性的：扫码慢了、或在企业微信里直接点开链接被浏览器消费掉，
                # 都会在这里报「已失效」。自动换新码继续等，别直接判死。
                msg = str(e)
                if ("失效" in msg or "过期" in msg) and time.time() < end:
                    log("  [~] 这张码的临时密码已过期，自动换新码")
                    self.s.cookies.clear()
                    time.sleep(1)        # 别把二维码刷成一秒一张
                    continue
                return None, msg
            if not (j.get("data") or {}).get("sessionId"):
                return None, "临时密码登录没有返回 sessionId: %s" % (j.get("meta") or j)
            ad = (self.authorize() or {}).get("data") or {}
            code = ad.get("authorizeCode") or ""
            if not code:
                return None, "扫码后仍未直接授权(%s)" % (ad.get("resultType")
                                                         or ad.get("resultDesc") or ad)
            try:
                return self.session_from_ticket(code), ""
            except CasError as e:
                return None, str(e)
        return None, "等了 %d 秒没扫到二维码" % timeout


def qr_login(timeout=300, log=print, deliver=deliver_local):
    """便捷入口：返回 (session, 错误信息)"""
    return CasQrLogin().qr_login(timeout=timeout, log=log, deliver=deliver)


def main():
    s, err = qr_login()
    if not s:
        print("[X] 扫码登录失败: %s" % err)
        return 1
    print("[OK] 教务会话已建立，cookie: %s" % sorted({c.name for c in s.cookies}))
    return 0


if __name__ == "__main__":
    sys.exit(main())
