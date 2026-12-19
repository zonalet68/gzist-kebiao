package com.gzist.kebiao;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Base64;

import org.json.JSONObject;

import java.math.BigInteger;
import java.net.URLEncoder;
import java.util.HashMap;
import java.util.Map;

/**
 * 新版统一认证（CAS release5.2，2026-12 升级）企业微信扫码登录。
 *
 * 2026-12-16 起账密登录必触发短信二次验证、旧 v1/tickets 链路失效，
 * 只剩 third/oauth 扫码这条不校验密码、不发短信的通道：
 *
 *   qrcode/gen -> qrcode/check(tempPwd) -> sso/auth/login(loginType=tempPwd)
 *   -> 换票据(GET CAS 登录页 302 出的 ticket，失败才用 sso/cas/authorize)
 *   -> GET 教务 service?ticket= 建会话（补 ;jsessionid= 并用课表接口校验）
 *
 * 注意：教务在 CAS 里登记的是 http 版 service，用 https 调 authorize 会回 unregistered。
 * 所有方法都是阻塞调用，必须在后台线程执行。
 */
public class QrLogin {

    private static final String CAS = Str.auth();                       // https://ids.gzist.edu.cn/lyuapServer
    private static final String IDS_ORIGIN = CAS.contains("/lyuapServer")
            ? CAS.substring(0, CAS.indexOf("/lyuapServer")) : CAS;
    private static final String JW_HOST = Str.host();
    /** CAS 登记的应用入口（必须 http），用它换 authorizeCode 与建教务会话 */
    private static final String SERVICE_HTTP = "http://" + JW_HOST + "/sso/lyiotlogin";

    /**
     * 教务真正在 CAS 登记的是哪个 service，各校不同，写死一个就会「应用未注册」。
     * 这里按顺序试，谁返回 authorizeCode 就用谁。
     */
    private static final String[] SERVICE_CANDIDATES = {
            SERVICE_HTTP,
            "https://" + JW_HOST + "/sso/lyiotlogin",
            "http://" + JW_HOST + "/",
            "https://" + JW_HOST + "/",
            "http://" + JW_HOST + "/jsxsd/",
            "https://" + JW_HOST + "/jwglxt/",
            "http://" + JW_HOST + "/sso/login",
    };

    /** 当前生效的 service（发现成功后固定下来，后续 ticket 也用它） */
    private static volatile String SERVICE = SERVICE_HTTP;

    /** 从教务首页 302 里探测到的、CAS 真正登记的 service（后台线程填，授权时优先用） */
    private static volatile String DISCOVERED = "";

    private static final String URL_QR_GEN = CAS + "/third/oauth/qrcode/gen";
    private static final String URL_QR_CHECK = CAS + "/third/oauth/qrcode/check";
    private static final String URL_LOGIN = CAS + "/sso/auth/login";
    private static final String URL_AUTHORIZE = CAS + "/sso/cas/authorize";

    private static final String BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private static final long POLL_INTERVAL_MS = 2000L;
    private static final int DEFAULT_EXPONENT = 65537;

    /** 扫码入口平台：微信 / 企业微信服务端等价并由服务端确认，客户端固定企业微信，不再提供切换 */
    static volatile String platform = "weChatCp";

    public static void setPlatform(String p) {
        if (p != null && !p.isEmpty()) platform = p;
    }

    public interface Callback {
        /** 二维码已就绪（主线程显示） */
        void onQr(Bitmap bmp, String tip);
        /** 过程提示 */
        void onStatus(String msg);
    }

    private final HttpClient http = new HttpClient();
    private final Callback cb;

    private BigInteger modulus;
    private int exponent = DEFAULT_EXPONENT;

    /**
     * 上报给 CAS 的公网出口 IP。
     * 学校 CAS 前置代理会把客户端识别成内网地址（日志里的 ip:10.19.3.15 就是它）
     * 并直接判黑名单，所以每个请求都必须显式带真实公网 IP。
     * null=还没取过，""=取过但失败，其他=可用公网 IP
     */
    private static volatile String CLIENT_IP;
    /** 手动指定的公网 IP（自动获取失败时用），优先级最高 */
    private static volatile String MANUAL_IP = "";
    /** 上次自动取 IP 失败的时间（60 秒内不重复试，避免拖慢出码） */
    private static volatile long IP_FAIL_AT;

    /** 上次登录成功时用过的公网 IP（App 落盘，下次启动直接用） */
    public static void setClientIp(String ip) {
        if (ip != null && !ip.isEmpty() && !isPrivateIp(ip.trim())) CLIENT_IP = ip.trim();
    }

    public static String getClientIp() {
        String v = CLIENT_IP;
        return v == null ? "" : v;
    }

    public static void setManualIp(String ip) {
        MANUAL_IP = ip == null ? "" : ip.trim();
        if (!MANUAL_IP.isEmpty()) CLIENT_IP = MANUAL_IP;
    }

    public static String getManualIp() {
        return MANUAL_IP == null ? "" : MANUAL_IP;
    }

    /** 当前二维码对应的微信 OAuth 链接（可直接在企业微信里打开完成登录） */
    private volatile String shareUrl = "";
    /** 当前二维码 PNG，用于「保存图片」后相册识别 */
    private volatile byte[] qrPng;
    private volatile boolean cancelled = false;

    public QrLogin(Callback cb) {
        this.cb = cb;
        http.setUserAgent(BROWSER_UA);
        http.setTimeout(15000);
        prefetch();
    }

    private static volatile boolean warmed = false;

    /**
     * 后台预热：公钥要一次额外请求，放在构造时取，免得第一张二维码被它拖慢。
     * 出口 IP 不放这里 —— 它是风控必需项（缺了直接判黑名单），必须同步拿到。
     */
    private void prefetch() {
        if (warmed) return;
        warmed = true;
        new Thread(() -> {
            final HttpClient c = new HttpClient();
            c.setUserAgent(BROWSER_UA);
            c.setTimeout(4000);
            try {
                HttpClient.Response r = c.get(CAS + "/common/crypto/public/query");
                JSONObject d = new JSONObject(r.body).optJSONObject("data");
                String mod = d == null ? "" : d.optString("cryptoModulus", "");
                if (!mod.isEmpty()) {
                    modulus = new BigInteger(mod, 10);
                    try {
                        exponent = Integer.parseInt(d.optString("cryptoPublicExponent", "" + DEFAULT_EXPONENT));
                    } catch (Exception ignored) {
                    }
                    Diag.log("公钥就绪");
                }
            } catch (Throwable ignored) {
            }
            discoverService();
        }, "qr-prefetch").start();
    }

    /**
     * 问教务「你在 CAS 登记的 service 是什么」：未登录访问 /jwglxt/ 会被 302 到
     * CAS 登录页，Location 里的 ?service= 就是权威答案（比猜候选地址可靠）。
     * 放后台跑，不耽误出码。
     */
    private void discoverService() {
        String[] probes = {"https://" + JW_HOST + "/jwglxt/", "http://" + JW_HOST + "/jwglxt/",
                "https://" + JW_HOST + "/"};
        for (String p : probes) {
            try {
                java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                        new java.net.URL(p).openConnection();
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(6000);
                c.setReadTimeout(6000);
                c.setRequestProperty("User-Agent", BROWSER_UA);
                int sc = c.getResponseCode();
                String loc = c.getHeaderField("Location");
                c.disconnect();
                Diag.log("首页探测 " + p + " HTTP=" + sc + " -> " + loc);
                if (loc == null) continue;
                int i = loc.indexOf("service=");
                if (i <= 0) continue;
                String svc = java.net.URLDecoder.decode(loc.substring(i + "service=".length()), "UTF-8");
                int amp = svc.indexOf('&');
                if (amp > 0) svc = svc.substring(0, amp);
                if (svc.startsWith("http")) {
                    DISCOVERED = svc;
                    Diag.log("登录页登记的 service=" + svc);
                    return;
                }
            } catch (Throwable e) {
                Diag.log("首页探测失败 " + p + " : " + e);
            }
        }
    }

    public void cancel() {
        cancelled = true;
    }

    public String getShareUrl() {
        return shareUrl == null ? "" : shareUrl;
    }

    public byte[] getQrPng() {
        return qrPng;
    }

    /**
     * 二维码里装的是一条微信 OAuth 链接（state=traceId），不用解码图片，
     * 由 traceId 直接拼出来就能发到企业微信里点开：微信授权 → 学校 SSO →
     * App 这边轮询立刻拿到 tempPwd，等于「扫自己发出去的链接」。
     */
    public static String buildShareUrl(String traceId) {
        if (traceId == null || traceId.isEmpty()) return "";
        try {
            return "https://open.weixin.qq.com/connect/oauth2/authorize?appid=wx22e5a090e007fc84"
                    + "&redirect_uri=" + URLEncoder.encode("https://ids.gzist.edu.cn/third/oauth/authorize", "UTF-8")
                    + "&response_type=code&scope=snsapi_base&state=" + traceId
                    + "#wechat_redirect";
        } catch (Exception e) {
            return "";
        }
    }

    /** 扫码登录（阻塞）。成功返回教务会话 cookie，失败抛异常（消息可直接展示） */
    public Map<String, String> start(long timeoutSec) throws Exception {
        cancelled = false;
        shareUrl = "";
        qrPng = null;
        Diag.log("开始扫码登录 host=" + hostOf(CAS) + " service=" + SERVICE_HTTP);
        ensureClientIp();                  // 必须先有公网 IP，否则服务端按内网 IP 拉黑
        long end = System.currentTimeMillis() + timeoutSec * 1000L;
        String lastDesc = "";
        int blockRetry = 0;
        outer:
        while (System.currentTimeMillis() < end) {
            if (cancelled) throw new Exception("已取消");
            http.clearCookies();          // 每张码都从干净会话开始
            String full = fullSsoUrl();
            JSONObject d;
            try {
                d = genQr(full);
            } catch (Exception e) {
                String m = e.getMessage() == null ? "" : e.getMessage();
                if (isIpBlocked(m) && blockRetry < 2 && refetchIp()) {
                    blockRetry++;
                    if (cb != null) cb.onStatus("已切换公网出口 IP，正在重新出码...");
                    continue;
                }
                throw e;
            }
            String traceId = s(d, "traceId");
            long ttl = Math.min(300_000L, Math.max(1000L, end - System.currentTimeMillis()));
            if (cb != null) cb.onStatus("请用企业微信扫码或打开分享链接（" + (ttl / 1000) + " 秒内有效）");

            JSONObject cred = null;
            long deadline = System.currentTimeMillis() + ttl;
            while (System.currentTimeMillis() < deadline) {
                if (cancelled) throw new Exception("已取消");
                JSONObject c = checkQr(traceId, full);
                String rt = s(c, "resultType");
                String temp = s(c, "tempPwd");
                String desc = s(c, "resultDesc");
                if (isIpBlocked(desc)) {
                    Diag.log("命中 IP 风控: " + desc);
                    if (blockRetry < 2 && refetchIp()) {
                        blockRetry++;
                        if (cb != null) cb.onStatus("已切换公网出口 IP，正在重新出码...");
                        Thread.sleep(1000);
                        continue outer;
                    }
                    throw new Exception("教务风控：本机出口 IP 被拉黑（" + desc
                            + "），请换手机流量重试，或在「客户端 IP」里手动填写当前公网 IP");
                }
                if ("success".equals(rt) || "tempPwdLogin".equals(rt) || !temp.isEmpty()) {
                    cred = c;
                    Diag.log("轮询命中 resultType=" + rt + " tempPwd="
                            + (temp.isEmpty() ? "空" : temp.substring(0, Math.min(6, temp.length())) + "…"));
                    break;
                }
                if ("fail".equals(rt)) {
                    Diag.log("轮询失败: " + desc + " | " + Diag.brief(c.toString()));
                    if (desc.contains("失效") || desc.contains("过期")) break;   // 换一张新码
                    throw new Exception("扫码失败: " + (desc.isEmpty() ? "二维码已失效" : desc));
                }
                if (!desc.isEmpty() && !desc.equals(lastDesc)) {
                    lastDesc = desc;
                    Diag.log("轮询状态: " + desc);
                    if (cb != null) cb.onStatus(desc);
                }
                Thread.sleep(POLL_INTERVAL_MS);
            }
            if (cred == null) {
                if (System.currentTimeMillis() >= end) break;
                if (cb != null) cb.onStatus("二维码过期，正在换新码...");
                continue;
            }

            String tempPwd = s(cred, "tempPwd");
            if (tempPwd.isEmpty()) throw new Exception("扫码结果里没有临时密码");
            if (cb != null) cb.onStatus("扫码成功，正在换取登录票据...");

            try {
                // 扫码返回里的 fullSsoUrl 是微信回跳地址，不能当登录页用；
                // 必须和出码时一样用自己拼的登录页地址（参考实现 cas_qr.py 的做法）
                return authorizeByTempPwd(tempPwd, full);
            } catch (Exception e) {
                // 临时密码是短时一次性的：扫码太慢、或在企业微信里打开链接时已被浏览器消费，
                // 都会走到这里。此时自动换一张新码继续等，而不是直接报错退出。
                String m = e.getMessage() == null ? "" : e.getMessage();
                if (m.contains("失效") || m.contains("过期")) {
                    if (System.currentTimeMillis() >= end) throw e;
                    if (cb != null) cb.onStatus("这张码的临时密码已过期，已自动换新码，请重新扫");
                    Thread.sleep(1500);      // 避免异常时把二维码刷成一秒一张
                    continue;
                }
                throw e;
            }
        }
        throw new Exception("等待扫码超时");
    }

    // ==================== 工具 ====================

    /**
     * 取字符串：Android 的 optString 对 JSON null 会返回字面量 "null"，
     * 直接用它判断「有没有 tempPwd」会把 null 当成有效值，必须显式挡掉。
     */
    private static String s(JSONObject o, String key) {
        if (o == null || o.isNull(key)) return "";
        String v = o.optString(key, "");
        return "null".equals(v) ? "" : v;
    }

    // ==================== 1. 出码 ====================

    private static String fullSsoUrl() {
        try {
            return CAS + "/login?service=" + URLEncoder.encode(SERVICE, "UTF-8");
        } catch (Exception e) {
            return CAS + "/login";
        }
    }

    private JSONObject genQr(String full) throws Exception {
        JSONObject body = new JSONObject();
        body.put("businessType", "scanLogin");
        body.put("platformType", platform);
        body.put("fullSsoUrl", full);

        HttpClient.Response r = http.postJson(URL_QR_GEN, body.toString(), casHeaders(full));
        JSONObject j = new JSONObject(r.body);
        JSONObject meta = j.optJSONObject("meta");
        if (meta != null && !meta.optBoolean("success", true)) {
            Diag.log("出码失败: " + Diag.brief(r.body));
            throw new Exception("生成二维码失败: " + meta.optString("message", ""));
        }
        Diag.log("出码 OK traceId=" + s(j.optJSONObject("data"), "traceId"));
        JSONObject d = j.optJSONObject("data");
        if (d == null) throw new Exception("生成二维码失败: 响应无 data");
        String img = s(d, "qrcodeImgBase64");
        int comma = img.indexOf(',');
        String b64 = comma >= 0 ? img.substring(comma + 1) : img;
        byte[] png = Base64.decode(b64, Base64.DEFAULT);
        Bitmap bmp = BitmapFactory.decodeByteArray(png, 0, png.length);
        String traceId = s(d, "traceId");
        shareUrl = buildShareUrl(traceId);
        qrPng = png;
        if (bmp != null && cb != null) cb.onQr(bmp, traceId);
        return d;
    }

    private JSONObject checkQr(String traceId, String full) throws Exception {
        JSONObject body = new JSONObject();
        body.put("traceId", traceId);
        HttpClient.Response r = http.postJson(URL_QR_CHECK, body.toString(), casHeaders(full));
        JSONObject j = new JSONObject(r.body);
        JSONObject meta = j.optJSONObject("meta");
        if (meta != null && !meta.optBoolean("success", true)) {
            JSONObject d = new JSONObject();
            d.put("resultDesc", s(meta, "message"));
            return d;
        }
        JSONObject d = j.optJSONObject("data");
        return d == null ? new JSONObject() : d;
    }

    // ==================== 2. 换票 ====================

    /** 临时密码换 SSO 会话，再一路换到教务会话；返回教务 cookie */
    private Map<String, String> authorizeByTempPwd(String tempPwd, String full) throws Exception {
        ensureClientIp();          // 风控头缺 X-Forwarded-For 会被当成异常客户端
        // 明文提交 + loginType=tempPwd；RSA 加密会被当成普通密码校验
        JSONObject body = new JSONObject();
        body.put("credential", tempPwd);
        body.put("loginType", "tempPwd");
        HttpClient.Response r = http.postJson(URL_LOGIN, body.toString(), casHeaders(full));
        JSONObject j = new JSONObject(r.body);
        JSONObject meta = j.optJSONObject("meta");
        Diag.log("tempPwd登录 HTTP=" + r.statusCode + " body=" + Diag.brief(r.body));
        if (meta != null && !meta.optBoolean("success", true)) {
            throw new Exception("临时密码登录失败: " + meta.optString("message", ""));
        }
        JSONObject d = j.optJSONObject("data");
        String sid = s(d, "sessionId");
        if (sid.isEmpty()) throw new Exception("临时密码登录没有返回 sessionId");
        // 不写 SSO_SESSION，后续授权只会回 sessionExpired
        Map<String, String> ck = new HashMap<>();
        ck.put("SSO_SESSION", sid);
        http.setCookiesForHost(hostOf(CAS), ck);
        return signIn(full);
    }

    /**
     * 逐个 service 走完整条链路：授权拿票 → 用票换教务会话。
     *
     * 只按「授权成功」选 service 是不够的：实测 CAS 对 https://jw/ 这种根地址
     * 会直接发 authorizeCode，但拿这张票去换会话是 404；必须换到教务会话
     * 真的可用（课表接口有数据）才算命中。
     */
    private Map<String, String> signIn(String full) throws Exception {
        Diag.log("authorize 前 cookie=" + http.getCookiesForHost(hostOf(CAS)).keySet());
        java.util.List<String> list = serviceList();
        Exception last = null;
        for (String svc : list) {
            String code;
            try {
                code = authorizeFor(svc, full);
            } catch (Exception e) {
                Diag.log("service " + svc + " 授权失败: " + e.getMessage());
                last = e;
                continue;
            }
            try {
                Map<String, String> ck = sessionFromTicket(svc, code);
                SERVICE = svc;
                Diag.log("service 命中(全链路): " + svc);
                return ck;
            } catch (Exception e) {
                Diag.log("service " + svc + " 换会话失败: " + e.getMessage());
                last = e;
            }
        }
        throw last == null ? new Exception("授权失败") : last;
    }

    /** 候选 service：当前生效的优先，其次脚本写死的官方入口与常见变体 */
    private java.util.List<String> serviceList() {
        java.util.List<String> list = new java.util.ArrayList<>();
        if (!DISCOVERED.isEmpty()) list.add(DISCOVERED);
        if (SERVICE != null && !SERVICE.isEmpty() && !list.contains(SERVICE)) list.add(SERVICE);
        for (String c : SERVICE_CANDIDATES) if (!list.contains(c)) list.add(c);
        return list;
    }

    /** 单个 service 换 authorizeCode：先浏览器跳转流，再官方 JSON 授权接口 */
    private String authorizeFor(String svc, String full) throws Exception {
        String tk = ticketFromBrowserFlow(svc);
        if (!tk.isEmpty()) {
            Diag.log("授权命中(浏览器流): " + svc);
            return tk;
        }
        JSONObject ab = new JSONObject();
        ab.put("accessAppLoginUrl", svc);
        ab.put("fullSsoUrl", full);
        String lastRt = "", lastDesc = "";
        for (int attempt = 0; attempt < 2; attempt++) {
            HttpClient.Response r = http.postJson(URL_AUTHORIZE, ab.toString(), casHeaders(full));
            JSONObject d = new JSONObject(r.body).optJSONObject("data");
            Diag.log("authorize svc=" + svc + " HTTP=" + r.statusCode
                    + " body=" + Diag.brief(r.body, 1000));
            if (d == null) break;
            String code = s(d, "authorizeCode");
            if (!code.isEmpty()) return code;
            lastRt = s(d, "resultType");
            lastDesc = s(d, "resultDesc");
            if (!"sessionExpired".equals(lastRt)) break;
            try {
                Thread.sleep(400);
            } catch (InterruptedException ignored) {
            }
        }
        if ("unregistered".equals(lastRt)) {
            throw new Exception("service 未在 CAS 登记（" + lastDesc + "）");
        }
        if ("sessionExpired".equals(lastRt) || lastDesc.contains("过期") || lastDesc.contains("未登录")) {
            throw new Exception("统一认证会话已失效，请重新扫码登录");
        }
        throw new Exception("授权失败(" + (lastRt.isEmpty() ? "未知" : lastRt) + ")"
                + (lastDesc.isEmpty() ? "" : "：" + lastDesc));
    }

    /**
     * 浏览器跳转流换 ticket：不跟随跳转，逐跳读 Location，
     * 一旦出现 ticket=ST-xxx 就返回（CAS 已认可本次 service）。
     */
    private String ticketFromBrowserFlow(String svc) {
        try {
            StringBuilder ck = new StringBuilder();
            for (Map.Entry<String, String> e : http.getCookiesForHost(hostOf(CAS)).entrySet()) {
                if (ck.length() > 0) ck.append("; ");
                ck.append(e.getKey()).append('=').append(e.getValue());
            }
            String url = CAS + "/login?service=" + URLEncoder.encode(svc, "UTF-8");
            for (int hop = 0; hop < 6; hop++) {
                java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                        new java.net.URL(url).openConnection();
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(10000);
                c.setReadTimeout(10000);
                c.setRequestProperty("User-Agent", BROWSER_UA);
                c.setRequestProperty("Accept", "text/html,application/xhtml+xml,*/*");
                if (ck.length() > 0) c.setRequestProperty("Cookie", ck.toString());
                int sc = c.getResponseCode();
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null || loc.isEmpty()) {
                    Diag.log("浏览器流 HTTP=" + sc + " 无跳转");
                    return "";
                }
                int t = loc.indexOf("ticket=");
                if (t > 0) {
                    String tk = loc.substring(t + "ticket=".length());
                    int amp = tk.indexOf('&');
                    if (amp > 0) tk = tk.substring(0, amp);
                    Diag.log("浏览器流拿到 ticket");
                    return java.net.URLDecoder.decode(tk, "UTF-8");
                }
                if (loc.startsWith("/")) loc = IDS_ORIGIN + loc;
                Diag.log("浏览器流 HTTP=" + sc + " -> " + loc);
                url = loc;
            }
        } catch (Throwable e) {
            Diag.log("浏览器流异常: " + e);
        }
        return "";
    }

    /**
     * authorizeCode 换教务业务会话（参考实现 session_from_ticket）：
     * 用全新的会话发（别复用 CAS 的 cookie），从最终 URL 里补 ;jsessionid=，
     * 最后打一次课表接口确认会话真的可用。
     *
     * 票是给哪个 service 出的，就只能在那个 service 校验；但教务把「CAS 登记入口」
     * 和「真正处理 ticket 的入口」分开了（根地址出票、/sso/lyiotlogin 收票），
     * 所以这里按入口列表逐个试，404/没 cookie 就换下一个。
     */
    private Map<String, String> sessionFromTicket(String svc, String code) throws Exception {
        String enc = URLEncoder.encode(code, "UTF-8");
        java.util.List<String> urls = new java.util.ArrayList<>();
        if (svc != null && svc.contains("/sso/")) {
            urls.add(joinTicket(svc, enc));
        } else {
            urls.add("http://" + JW_HOST + "/sso/lyiotlogin?ticket=" + enc);
            urls.add("https://" + JW_HOST + "/sso/lyiotlogin?ticket=" + enc);
            urls.add(joinTicket(svc == null || svc.isEmpty() ? SERVICE : svc, enc));
        }
        for (String u : urls) {
            Map<String, String> ck = tryTicket(u);
            if (!ck.isEmpty()) return ck;
        }
        throw new Exception("票换不到教务会话（入口均未返回 cookie）");
    }

    private static String joinTicket(String base, String enc) {
        if (base == null || base.isEmpty()) base = "http://" + JW_HOST + "/sso/lyiotlogin";
        return base + (base.contains("?") ? "&" : "?") + "ticket=" + enc;
    }

    /** 用一张票请求某个入口；拿到可用 cookie 返回，否则返回空表 */
    private Map<String, String> tryTicket(String url) {
        try {
            HttpClient c = new HttpClient();
            c.setUserAgent(BROWSER_UA);
            c.setTimeout(15000);
            HttpClient.Response r = c.get(url);
            String u = r.finalUrl == null ? "" : r.finalUrl;
            int i = u.toLowerCase().indexOf(";jsessionid=");
            if (i > 0) {
                String v = u.substring(i + ";jsessionid=".length());
                int semi = v.indexOf(';');
                if (semi > 0) v = v.substring(0, semi);
                int q = v.indexOf('?');
                if (q > 0) v = v.substring(0, q);
                if (v.length() >= 16) {
                    Map<String, String> jw = new HashMap<>();
                    jw.put("JSESSIONID", v);
                    c.setCookiesForHost(JW_HOST, jw);
                    Diag.log("jsessionid 已补齐");
                }
            }
            Map<String, String> cookies = new HashMap<>(c.getCookiesForHost(JW_HOST));
            Diag.log("换会话 " + url + " HTTP=" + r.statusCode + " cookies=" + cookies.keySet()
                    + (cookies.isEmpty() ? " body=" + Diag.brief(r.body, 300) : ""));
            if (cookies.isEmpty()) return new HashMap<>();
            if (!verifyJw(c)) {
                Diag.log("换会话后课表校验失败，试下一个入口");
                return new HashMap<>();
            }
            return new HashMap<>(c.getCookiesForHost(JW_HOST));
        } catch (Throwable e) {
            Diag.log("换会话异常 " + url + " : " + e);
            return new HashMap<>();
        }
    }

    /** 用课表接口验证教务会话：能返回 kbList/xsxx 就算登录成功 */
    private boolean verifyJw(HttpClient c) {
        try {
            String body = Str.pXnm() + KbEngine.xnm() + Str.pXqm() + KbEngine.xqm()
                    + Str.pDoType() + Str.pXh() + Str.pKblx();
            HttpClient.Response r = c.postForm(Str.kb(), body);
            String b = r.body == null ? "" : r.body;
            boolean ok = b.contains("\"kbList\"") || b.contains("\"xsxx\"");
            Diag.log("会话校验 HTTP=" + r.statusCode + " ok=" + ok);
            return ok;
        } catch (Throwable e) {
            Diag.log("会话校验异常: " + e);
            return false;
        }
    }

    /** 当前持有的统一认证侧 cookie（SSO_SESSION 等），用于下次静默续期 */
    public Map<String, String> getCasCookies() {
        return new HashMap<>(http.getCookiesForHost(hostOf(CAS)));
    }

    /**
     * 静默续期：用上次登录留下的统一认证会话直接换新的教务会话，不用再扫码。
     * 教务会话通常比 CAS 会话短命，所以「App 放几天再打开」大多能靠这条路直接进。
     * 失败（CAS 会话也过期）抛异常，由界面回落到扫码。
     */
    public Map<String, String> resume(Map<String, String> casCookies) throws Exception {
        if (casCookies == null || casCookies.isEmpty()) {
            throw new Exception("没有可复用的统一认证会话");
        }
        http.clearCookies();
        http.setCookiesForHost(hostOf(CAS), new HashMap<>(casCookies));
        ensureClientIp();              // 静默续期同样要带公网 IP，否则被判黑名单
        String full = fullSsoUrl();
        return signIn(full);
    }

    // ==================== 请求头 / 工具 ====================

    private Map<String, String> casHeaders(String full) {
        Map<String, String> h = new HashMap<>();
        h.put("Origin", IDS_ORIGIN);
        h.put("Referer", full);
        h.put("Accept", "application/json, text/plain, */*");
        h.put("Accept-Language", "zh-CN,zh;q=0.9");
        h.put("loginToken", "loginToken");
        h.put("X-Requested-With", "XMLHttpRequest");
        String tok = loginUserToken();
        if (!tok.isEmpty()) h.put("loginUserToken", tok);
        // CAS 前置代理按 X-Forwarded-For 判风控：不带就按链路内网 IP(10.x) 拉黑
        String ip = CLIENT_IP == null ? "" : CLIENT_IP;
        if (!ip.isEmpty()) h.put("X-Forwarded-For", ip);
        return h;
    }

    /**
     * 确保拿到公网出口 IP（同步，最多等一次取 IP 的时间）。
     * 必须在上报前拿到：学校 CAS 看不到手机真实 IP，不带这个头就按代理内网 IP 判黑名单。
     */
    private void ensureClientIp() {
        if (!MANUAL_IP.isEmpty()) {
            CLIENT_IP = MANUAL_IP;
            Diag.log("出口IP=手动 " + MANUAL_IP);
            return;
        }
        String cur = CLIENT_IP;
        if (cur != null && !cur.isEmpty()) {
            Diag.log("出口IP=" + cur + "（缓存）");
            return;
        }
        if (cur != null && IP_FAIL_AT != 0
                && System.currentTimeMillis() - IP_FAIL_AT < 60000) {
            Diag.log("出口IP 未取到（60 秒内不重复试）");
            return;
        }
        HttpClient c = new HttpClient();
        c.setUserAgent(BROWSER_UA);
        c.setTimeout(6000);
        String ip = resolveClientIp(c);
        if (ip.isEmpty()) {
            IP_FAIL_AT = System.currentTimeMillis();
            Diag.log("出口IP 未取到，服务端可能按内网 IP 判黑名单");
            if (cb != null) cb.onStatus("未取到公网 IP，可能被风控拦截（可在「客户端 IP」手动填写）");
        } else {
            Diag.log("出口IP=" + ip);
        }
    }

    /** 服务端报 IP 黑名单：丢掉旧 IP 重新取一次，拿到新 IP 才能重试 */
    private boolean refetchIp() {
        if (!MANUAL_IP.isEmpty()) return false;
        CLIENT_IP = null;
        IP_FAIL_AT = 0;
        HttpClient c = new HttpClient();
        c.setUserAgent(BROWSER_UA);
        c.setTimeout(6000);
        String ip = resolveClientIp(c);
        if (ip.isEmpty()) {
            IP_FAIL_AT = System.currentTimeMillis();
            Diag.log("重取出口IP=失败");
            return false;
        }
        Diag.log("重取出口IP=" + ip);
        return true;
    }

    private static boolean isIpBlocked(String text) {
        if (text == null) return false;
        return text.contains("黑名单") || text.contains("blacklist")
                || text.contains("IP受限") || text.contains("IP 受限");
    }

    private String loginUserToken() {
        // 预热线程还没拿到公钥时最多等 1.2 秒，超时就先不带这个头，绝不把出码卡住
        if (modulus == null) {
            long end = System.currentTimeMillis() + 1200;
            while (modulus == null && System.currentTimeMillis() < end) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException ignored) {
                }
            }
        }
        if (modulus == null) return "";
        try {
            return rawRsa("lyasp" + System.currentTimeMillis());
        } catch (Exception e) {
            return "";
        }
    }

    /** 学校前端的 RSA：明文按模长分块、每块小端转整数、无填充，输出小写 16 进制 */
    private String rawRsa(String text) {
        byte[] data = text.getBytes();
        int size = (modulus.bitLength() + 7) / 8;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < data.length; i += size) {
            int len = Math.min(size, data.length - i);
            byte[] blk = new byte[len];
            System.arraycopy(data, i, blk, 0, len);
            BigInteger m = new BigInteger(1, reverse(blk));
            if (sb.length() > 0) sb.append(' ');
            sb.append(String.format("%0" + (size * 2) + "x",
                    m.modPow(BigInteger.valueOf(exponent), modulus)));
        }
        return sb.toString();
    }

    /** 小端打包：Java BigInteger 按大端解释，这里把字节序反过来 */
    private static byte[] reverse(byte[] in) {
        byte[] out = new byte[in.length];
        for (int i = 0; i < in.length; i++) out[i] = in[in.length - 1 - i];
        return out;
    }

    private String resolveClientIp(HttpClient cli) {
        if (!MANUAL_IP.isEmpty()) {
            CLIENT_IP = MANUAL_IP;
            return MANUAL_IP;
        }
        String v = CLIENT_IP;
        if (v != null && !v.isEmpty()) return v;
        // 国内接口优先：移动网络下 api.ipify.org / ifconfig.me 经常超时
        String[] srcs = {"https://myip.ipip.net", "https://4.ipw.cn", "https://ip.3322.net",
                "https://api.ipify.org", "https://ifconfig.me/ip"};
        java.util.regex.Pattern p = java.util.regex.Pattern.compile("(\\d{1,3}(?:\\.\\d{1,3}){3})");
        for (String u : srcs) {
            try {
                HttpClient.Response r = cli.get(u);
                java.util.regex.Matcher m = p.matcher(r.body == null ? "" : r.body);
                if (m.find() && !isPrivateIp(m.group(1))) {
                    CLIENT_IP = m.group(1);
                    return CLIENT_IP;
                }
            } catch (Throwable ignored) {
            }
        }
        CLIENT_IP = "";            // 标记「取过但失败」，60 秒内不再重复试
        return "";
    }

    private static boolean isPrivateIp(String ip) {
        try {
            String[] s = ip.split("\\.");
            int a = Integer.parseInt(s[0]);
            int b = Integer.parseInt(s[1]);
            if (a == 0 || a == 10 || a == 127 || a >= 224) return true;
            if (a == 192 && b == 168) return true;
            if (a == 172 && b >= 16 && b <= 31) return true;
            if (a == 100 && b >= 64 && b <= 127) return true;
            return false;
        } catch (Throwable e) {
            return true;
        }
    }

    private static String hostOf(String url) {
        try {
            return new java.net.URL(url).getHost();
        } catch (Exception e) {
            return "";
        }
    }
}
