package com.gzist.kebiao;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * 本地敏感数据加密：AES/GCM，密钥由 AndroidKeyStore 保管（不出安全硬件/TEE）
 * 落盘的密文带 "enc:" 前缀；读取时按前缀自动识别，兼容旧明文数据
 * 注意：只能防"文件被导出"场景；设备被 root 后任何本地存储都无法绝对安全
 */
public class KeystoreHelper {

    private static final String KEY_ALIAS = Str.alias();
    private static final String PREFIX = "enc:";
    private static final int IV_LEN = 12;   // GCM 标准 IV 长度

    private static SecretKey getKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (!ks.containsAlias(KEY_ALIAS)) {
            KeyGenerator kg = KeyGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            kg.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build());
            kg.generateKey();
        }
        return (SecretKey) ks.getKey(KEY_ALIAS, null);
    }

    /** 加密（幂等：已是密文或空串则原样返回） */
    public static String encrypt(String plain) {
        if (plain == null || plain.isEmpty() || plain.startsWith(PREFIX)) return plain;
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, getKey());
            byte[] iv = c.getIV();
            byte[] enc = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] out = new byte[iv.length + enc.length];
            System.arraycopy(iv, 0, out, 0, iv.length);
            System.arraycopy(enc, 0, out, iv.length, enc.length);
            return PREFIX + Base64.encodeToString(out, Base64.NO_WRAP);
        } catch (Exception e) {
            // 绝不把密码/Cookie 明文落盘：加密不可用时返回空串，强制下次重新登录
            return "";
        }
    }

    /** 解密（非密文原样返回；解密失败返回空串） */
    public static String decrypt(String stored) {
        if (stored == null) return "";
        if (!stored.startsWith(PREFIX)) return stored;
        try {
            byte[] data = Base64.decode(stored.substring(PREFIX.length()), Base64.NO_WRAP);
            if (data.length < IV_LEN + 16) return "";   // 密文损坏（IV + 至少 1 个 GCM tag 块）
            byte[] iv = new byte[IV_LEN];
            System.arraycopy(data, 0, iv, 0, IV_LEN);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, getKey(), new GCMParameterSpec(128, iv));
            return new String(c.doFinal(data, IV_LEN, data.length - IV_LEN), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    /** 是否为密文 */
    public static boolean isEncrypted(String s) {
        return s != null && s.startsWith(PREFIX);
    }
}
