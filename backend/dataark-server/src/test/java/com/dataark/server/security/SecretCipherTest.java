package com.dataark.server.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dataark.server.common.api.ApiException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class SecretCipherTest {

    /** 测试专用密钥（32 字节），不对应任何真实环境。 */
    private static final String TEST_KEY =
            Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));

    private static SecretCipher cipher() {
        return new SecretCipher(new SecretProperties(TEST_KEY, "k-test", null));
    }

    @Test
    @DisplayName("加密后可解密还原，且密文与明文不同")
    void encryptAndDecryptRoundTrip() {
        SecretCipher cipher = cipher();
        String password = "S3cret!密码#2026";

        EncryptedSecret encrypted = cipher.encrypt("ds_abc", password);

        assertThat(encrypted.ciphertext()).isNotBlank().doesNotContain(password);
        assertThat(encrypted.nonce()).isNotBlank();
        assertThat(encrypted.keyId()).isEqualTo("k-test");
        assertThat(cipher.decrypt("ds_abc", encrypted)).isEqualTo(password);
    }

    @Test
    @DisplayName("每次加密使用不同 nonce，避免相同明文产生相同密文")
    void nonceIsUniquePerEncryption() {
        SecretCipher cipher = cipher();

        EncryptedSecret first = cipher.encrypt("ds_abc", "same-password");
        EncryptedSecret second = cipher.encrypt("ds_abc", "same-password");

        assertThat(first.nonce()).isNotEqualTo(second.nonce());
        assertThat(first.ciphertext()).isNotEqualTo(second.ciphertext());
    }

    @Test
    @DisplayName("AAD 绑定数据源 ID：A 的密文不能在 B 上解密")
    void ciphertextIsBoundToDatasourceId() {
        SecretCipher cipher = cipher();
        EncryptedSecret encrypted = cipher.encrypt("ds_a", "password");

        assertThatThrownBy(() -> cipher.decrypt("ds_b", encrypted))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("解密失败")
                .extracting(e -> ((ApiException) e).code())
                .isEqualTo("SECRET_DECRYPT_FAILED");
    }

    @Test
    @DisplayName("密文被篡改时解密失败（GCM 认证标签生效）")
    void tamperedCiphertextFailsAuthentication() {
        SecretCipher cipher = cipher();
        EncryptedSecret encrypted = cipher.encrypt("ds_abc", "password");
        byte[] raw = Base64.getDecoder().decode(encrypted.ciphertext());
        raw[raw.length - 1] ^= 0x01;
        EncryptedSecret tampered = new EncryptedSecret(
                Base64.getEncoder().encodeToString(raw), encrypted.nonce(), encrypted.keyId());

        assertThatThrownBy(() -> cipher.decrypt("ds_abc", tampered)).isInstanceOf(ApiException.class);
    }

    @Test
    @DisplayName("未配置主密钥时明确拒绝，而不是明文降级")
    void refusesWhenKeyMissing() {
        SecretCipher cipher = new SecretCipher(new SecretProperties("", "k1", null));

        assertThat(cipher.isConfigured()).isFalse();
        assertThatThrownBy(() -> cipher.encrypt("ds_abc", "password"))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("DATAARK_MASTER_KEY")
                .extracting(e -> ((ApiException) e).code())
                .isEqualTo("MASTER_KEY_MISSING");
    }

    @Test
    @DisplayName("密钥长度不是 32 字节时启动即失败")
    void rejectsInvalidKeyLength() {
        String shortKey = Base64.getEncoder().encodeToString("too-short".getBytes(StandardCharsets.UTF_8));

        assertThatThrownBy(() -> new SecretCipher(new SecretProperties(shortKey, "k1", null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("32 字节");
    }

    @Test
    @DisplayName("密钥版本不一致时拒绝解密，提示重新录入")
    void rejectsKeyIdMismatch() {
        SecretCipher cipher = cipher();
        EncryptedSecret encrypted = cipher.encrypt("ds_abc", "password");
        EncryptedSecret otherKeyId =
                new EncryptedSecret(encrypted.ciphertext(), encrypted.nonce(), "old-key");

        assertThatThrownBy(() -> cipher.decrypt("ds_abc", otherKeyId))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("密钥版本");
    }
}
