package com.gzist.kebiao;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.regex.*;

/**
 * HTTP 客户端 — 替代 main.c 中的 WinINet http_do
 * 支持 GET/POST、自动重定向、Cookie 管理
 */
public class HttpClient {

    public static class Response {
        public int statusCode;
        public Map<String, String> headers = new HashMap<>();
        public String body = "";
        public byte[] bodyBytes;
        /** 最后一跳的完整 URL（教务会往 URL 里写 ;jsessionid=，必须从这里取） */
        public String finalUrl = "";
    }

    private final Map<String, Map<String, String>> cookieJar = new HashMap<>();
    private static final String DEFAULT_UA =
        "Mozilla/5.0 (Linux; Android 12; Pixel 6) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36";
    private static final int TIMEOUT = 30000;

    /** 单请求超时可覆盖：出码/查公钥这类「宁可放弃也别卡住」的请求用短超时 */
    private int timeout = TIMEOUT;

    public void setTimeout(int ms) {
        if (ms > 0) this.timeout = ms;
    }

    /** 默认伪装移动端 UA；扫码会话需要浏览器 UA，用 setUserAgent 覆盖 */
    private String userAgent = DEFAULT_UA;

    public void setUserAgent(String ua) {
        if (ua != null && !ua.isEmpty()) {
            this.userAgent = ua;
        }
    }

    /**
     * 发送 HTTP 请求, 自动跟随重定向 (最多 6 跳)
     */
    public Response request(String method, String urlStr, String contentType,
                            String body, Map<String, String> extraHeaders) throws Exception {
        Response finalResp = new Response();
        String currentUrl = urlStr;

        for (int hop = 0; hop < 6; hop++) {
            URL url = new URL(currentUrl);
            String host = url.getHost();

            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(timeout);
            conn.setReadTimeout(timeout);
            conn.setInstanceFollowRedirects(false); // 手动处理重定向
            conn.setRequestProperty("User-Agent", userAgent);
            conn.setRequestProperty("Accept", "*/*");

            // 注入 Cookie
            String cookieHeader = buildCookieHeader(host);
            if (!cookieHeader.isEmpty()) {
                conn.setRequestProperty("Cookie", cookieHeader);
            }

            // 注入额外 headers
            if (extraHeaders != null) {
                for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
                    conn.setRequestProperty(e.getKey(), e.getValue());
                }
            }

            // POST body
            if (body != null && !body.isEmpty()) {
                conn.setDoOutput(true);
                if (contentType != null) {
                    conn.setRequestProperty("Content-Type", contentType);
                } else {
                    conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                }
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body.getBytes("UTF-8"));
                }
            }

            finalResp.finalUrl = currentUrl;
            finalResp.statusCode = conn.getResponseCode();

            // 读取响应头
            Map<String, List<String>> headerFields = conn.getHeaderFields();
            for (Map.Entry<String, List<String>> entry : headerFields.entrySet()) {
                String key = entry.getKey();
                if (key == null) continue;
                List<String> values = entry.getValue();
                if (!values.isEmpty()) {
                    finalResp.headers.put(key, values.get(0));
                }
            }

            // 处理 Set-Cookie（HTTP 头名大小写不敏感）
            List<String> setCookies = headerIgnoreCase(headerFields, "Set-Cookie");
            if (setCookies != null) {
                for (String sc : setCookies) {
                    parseSetCookie(host, sc);
                }
            }

            // 读取响应体
            InputStream is;
            try {
                is = conn.getInputStream();
            } catch (IOException e) {
                is = conn.getErrorStream();
            }
            if (is != null) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) != -1) {
                    baos.write(buf, 0, n);
                }
                is.close();
                finalResp.bodyBytes = baos.toByteArray();
                finalResp.body = new String(finalResp.bodyBytes, "UTF-8");
            }

            // 处理重定向
            int code = finalResp.statusCode;
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String location = headerValueIgnoreCase(finalResp.headers, "Location");
                if (location != null && !location.isEmpty()) {
                    // 明文 http 重定向: 同主机升级为 https 继续跟随(教务门户支持 https,
                    // 该跳会下发后续会话 Cookie, 不能停); 跨主机明文才放弃
                    if (location.startsWith("http://")) {
                        URL loc = new URL(location);
                        if (loc.getHost().equals(host)) {
                            location = "https://" + location.substring("http://".length());
                        } else {
                            conn.disconnect();
                            break;
                        }
                    }
                    if (location.startsWith("http")) {
                        currentUrl = location;
                    } else {
                        currentUrl = new URL(currentUrl).getProtocol() + "://" + host + location;
                    }
                    conn.disconnect();
                    continue;
                }
            }

            conn.disconnect();
            break;
        }

        return finalResp;
    }

    public Response get(String url) throws Exception {
        return request("GET", url, null, null, null);
    }

    public Response postForm(String url, String body) throws Exception {
        return request("POST", url, "application/x-www-form-urlencoded", body, null);
    }

    public Response postJson(String url, String body, Map<String, String> extraHeaders) throws Exception {
        if (extraHeaders == null) extraHeaders = new HashMap<>();
        extraHeaders.put("Content-Type", "application/json");
        return request("POST", url, "application/json", body, extraHeaders);
    }

    /** HTTP 头名大小写不敏感查找（Map<String,List<String>>） */
    private static List<String> headerIgnoreCase(Map<String, List<String>> headers, String name) {
        if (headers == null) return null;
        for (Map.Entry<String, List<String>> e : headers.entrySet()) {
            if (name.equalsIgnoreCase(e.getKey())) return e.getValue();
        }
        return null;
    }

    /** HTTP 头名大小写不敏感查找（Map<String,String>），改名避免与 List 版泛型擦除冲突 */
    private static String headerValueIgnoreCase(Map<String, String> headers, String name) {
        if (headers == null) return null;
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (name.equalsIgnoreCase(e.getKey())) return e.getValue();
        }
        return null;
    }

    // ==================== Cookie 管理 ====================

    private String buildCookieHeader(String host) {
        Map<String, String> cookies = cookieJar.get(host);
        if (cookies == null || cookies.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : cookies.entrySet()) {
            if (sb.length() > 0) sb.append("; ");
            sb.append(e.getKey()).append("=").append(e.getValue());
        }
        return sb.toString();
    }

    private void parseSetCookie(String host, String header) {
        // 只取 name=value, 丢弃 Path/HttpOnly 等
        int semi = header.indexOf(';');
        String kv = (semi >= 0) ? header.substring(0, semi).trim() : header.trim();
        int eq = kv.indexOf('=');
        if (eq <= 0) return;
        String name = kv.substring(0, eq).trim();
        String value = kv.substring(eq + 1).trim();
        cookieJar.computeIfAbsent(host, k -> new HashMap<>()).put(name, value);
    }

    public String getCookie(String host, String name) {
        Map<String, String> cookies = cookieJar.get(host);
        if (cookies == null) return "";
        String v = cookies.get(name);
        return v != null ? v : "";
    }

    public void clearCookies() {
        cookieJar.clear();
    }

    public Map<String, String> getCookiesForHost(String host) {
        return cookieJar.getOrDefault(host, new HashMap<>());
    }

    public void setCookiesForHost(String host, Map<String, String> cookies) {
        cookieJar.computeIfAbsent(host, k -> new HashMap<>()).putAll(cookies);
    }
}

