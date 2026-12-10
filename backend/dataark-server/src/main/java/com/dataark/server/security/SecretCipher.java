package com.dataark.server.security;

import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.api.ErrorCodes;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * 敏感凭据加解密（AES-256-GCM）。
 *
 * <p>设计要点：
 * <ol>
 *   <li>主密钥只从配置/环境变量读取（Base64 的 32 字节），**没有默认值**，避免“开发密钥”流入生产；</li>
 *   <li>每次加密使用 12 字节随机 nonce，密文与 nonce 分列存储；</li>
 *   <li>AAD 绑定「用途 + 记录 ID」（{@code dataark:<scope>:<id>}），
 *       防止把 A 的密文搬到 B 记录上仍能解密，也防止数据源密码与统一登录密钥互换使用；</li>
 *   <li>未配置主密钥时不是“明文降级”，而是明确拒绝保存/读取凭据。</li>
 * </ol>
 *
 * <p>关于 scope：{@code datasource} 是数据源密码，{@code sso} 是统一登录共享密钥。
 * AAD 的拼法与历史版本完全一致（{@code dataark:datasource:<id>}），**既有密文无需迁移**。
 */
@Component
@EnableConfigurationProperties(SecretProperties.class)
public class SecretCipher {

    /** 数据源密码的 AAD 用途（历史值，不能改，否则既有密文解不开）。 */
    public static final String SCOPE_DATASOURCE = "datasource";
    /** 统一登录共享密钥（PSK）的 AAD 用途。 */
    public static final String SCOPE_SSO = "sso";

    private static final String AAD_PREFIX = "dataark:";
    private static final int NONCE_BYTES = 12;
    private static final int KEY_BYTES = 32;

    private final SecretKeySpec key;
    private final String keyId;
    private final SecureRandom secureRandom = new SecureRandom();
    private final boolean configured;

    public SecretCipher(SecretProperties properties) {
        String rawKey = properties.masterKey();
        this.keyId = properties.masterKeyId();
        if (rawKey == null || rawKey.isBlank()) {
            this.key = null;
            this.configured = false;
            return;
        }
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(rawKey.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("dataark.security.master-key 不是合法的 Base64 字符串", e);
        }
        if (decoded.length != KEY_BYTES) {
            throw new IllegalStateException(
                    "dataark.security.master-key 解码后必须是 " + KEY_BYTES + " 字节（AES-256），实际 " + decoded.length + " 字节");
        }
        this.key = new SecretKeySpec(decoded, "AES");
        this.configured = true;
    }

    public boolean isConfigured() {
        return configured;
    }

    public EncryptedSecret encrypt(String datasourceId, String plaintext) {
        return encryptFor(SCOPE_DATASOURCE, datasourceId, plaintext);
    }

    public String decrypt(String datasourceId, EncryptedSecret secret) {
        return decryptFor(SCOPE_DATASOURCE, datasourceId, secret);
    }

    /**
     * 按用途加密（数据源密码 / 统一登录 PSK）。
     *
     * @param scope {@link #SCOPE_DATASOURCE} 或 {@link #SCOPE_SSO}
     */
    public EncryptedSecret encryptFor(String scope, String id, String plaintext) {
        requireConfigured();
        try {
            byte[] nonce = new byte[NONCE_BYTES];
            secureRandom.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, nonce));
            cipher.updateAAD(aad(scope, id));
            byte[] ciphertext = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            return new EncryptedSecret(
                    Base64.getEncoder().encodeToString(ciphertext),
                    Base64.getEncoder().encodeToString(nonce),
                    keyId);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(label(scope) + "加密失败", e);
        }
    }

    public String decryptFor(String scope, String id, EncryptedSecret secret) {
        requireConfigured();
        if (!keyId.equals(secret.keyId())) {
            throw new ApiException(
                    HttpStatus.INTERNAL_SERVER_ERROR,
                    ErrorCodes.SECRET_DECRYPT_FAILED,
                    "密文使用的密钥版本(" + secret.keyId() + ")与当前主密钥(" + keyId + ")不一致，请重新录入" + label(scope));
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(
                    Cipher.DECRYPT_MODE,
                    key,
                    new GCMParameterSpec(128, Base64.getDecoder().decode(secret.nonce())));
            cipher.updateAAD(aad(scope, id));
            return new String(
                    cipher.doFinal(Base64.getDecoder().decode(secret.ciphertext())), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new ApiException(
                    HttpStatus.INTERNAL_SERVER_ERROR,
                    ErrorCodes.SECRET_DECRYPT_FAILED,
                    label(scope) + "解密失败（密文可能被篡改或主密钥已更换）");
        }
    }

    /**
     * AAD 绑定「用途 + 记录 ID」，避免密文被跨记录/跨用途搬用。
     *
     * <p>拼接结果对数据源仍是 {@code dataark:datasource:<id>}，与历史版本逐字节一致——
     * 这是能安全改造的前提，改动拼接方式会让线上既有密文全部解不开。
     */
    static byte[] aad(String scope, String id) {
        return (AAD_PREFIX + scope + ":" + id).getBytes(StandardCharsets.UTF_8);
    }

    private static String label(String scope) {
        return SCOPE_SSO.equals(scope) ? "统一登录共享密钥" : "数据源密码";
    }

    private void requireConfigured() {
        if (!configured) {
            throw new ApiException(
                    HttpStatus.INTERNAL_SERVER_ERROR,
                    ErrorCodes.MASTER_KEY_MISSING,
                    "未配置凭据加密主密钥，请设置环境变量 DATAARK_MASTER_KEY（Base64 的 32 字节）");
        }
    }
}
