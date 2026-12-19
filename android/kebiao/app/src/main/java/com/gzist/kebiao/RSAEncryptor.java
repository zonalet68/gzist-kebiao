package com.gzist.kebiao;

import java.math.BigInteger;
import java.util.Random;

/**
 * RSA 密码加密 — 移植自 main.c 的 encrypt_password()
 * 与 login.js 的 encrypt(password) 等价:
 * 明文按 16bit 小端打包成大数, 输出 (m^65537 mod n) 的十六进制
 */
public class RSAEncryptor {

    // login.js 中的 RSA 公钥 (hex), 与 main.c 保持一致
    private static final String RSA_N_HEX =
        "00b5eeb166e069920e80bebd1fea4829d3d1f3216f2aabe79b6c47a3c18dcee5" +
        "fd22c2e7ac519cab59198ece036dcf289ea8201e2a0b9ded307f8fb704136eae" +
        "b670286f5ad44e691005ba9ea5af04ada5367cd724b5a26fdb5120cc95b643160" +
        "4bd219c6b7d83a6f8f24b43918ea988a76f93c333aa5a20991493d4eb1117e7b1";
    private static final BigInteger RSA_E = BigInteger.valueOf(65537);

    /**
     * 加密密码, 返回十六进制字符串
     */
    public static String encryptPassword(String password) {
        // 将密码按 16bit 小端打包成大数 (与 C 代码一致)
        byte[] pwdBytes = password.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        BigInteger m = BigInteger.ZERO;
        for (int i = 0; i < pwdBytes.length; i += 2) {
            int lo = pwdBytes[i] & 0xFF;
            int hi = (i + 1 < pwdBytes.length) ? (pwdBytes[i + 1] & 0xFF) : 0;
            BigInteger chunk = BigInteger.valueOf(lo | (hi << 8));
            m = m.add(chunk.shiftLeft(16 * (i / 2)));
        }

        BigInteger n = new BigInteger(RSA_N_HEX, 16);
        BigInteger result = m.modPow(RSA_E, n);

        // 输出十六进制 (与 big_to_hex 一致, 去掉前导零的 0000)
        String hex = result.toString(16);
        // 补齐到偶数长度
        if (hex.length() % 2 != 0) hex = "0" + hex;
        return hex;
    }

    /**
     * CAS 接口头 token = RSA('lyasp' + 毫秒时间戳)
     */
    public static String casToken() {
        long millis = System.currentTimeMillis();
        String raw = "lyasp" + millis;
        return encryptPassword(raw);
    }
}

