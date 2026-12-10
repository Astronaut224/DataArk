package com.dataark.server.auth.sso;

import com.dataark.server.security.EncryptedSecret;
import com.dataark.server.security.SecretCipher;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 解析「当前生效的」统一登录配置。
 *
 * <p>优先级只有一条规则：**界面保存过就以界面为准，否则用环境变量**。
 * 判据是 `sso_setting.ui_saved_at` 是否存在，而不是"值是否等于默认值"——
 * 后者会让"界面把开关关掉"被误判成"没配过"，回落环境变量又打开（这正是 engine_setting 那条
 * 「只存非默认值」约定不能照搬的原因）。
 *
 * <p>每次调用都读一次库：SQLite 本地单行查询的代价远小于把"配置变更如何失效缓存"这件事搞错的代价，
 * 而后者出问题的表现是"保存了但没生效"，极难排查。
 */
@Component
public class SsoConfigProvider {

    private static final Logger log = LoggerFactory.getLogger(SsoConfigProvider.class);

    private final SsoProperties properties;
    private final SsoSettingRepository repository;
    private final SecretCipher cipher;

    public SsoConfigProvider(SsoProperties properties, SsoSettingRepository repository, SecretCipher cipher) {
        this.properties = properties;
        this.repository = repository;
        this.cipher = cipher;
    }

    /** 当前生效配置（请求路径用这个）。 */
    public SsoEffectiveConfig current() {
        Optional<SsoSetting> ui = repository.find();
        if (ui.isEmpty()) {
            return fromEnv();
        }
        SsoSetting setting = ui.get();

        String secret = "";
        boolean secretUsable = true;
        if (setting.hasSecret()) {
            try {
                secret = cipher.decryptFor(SecretCipher.SCOPE_SSO, SsoSetting.SINGLETON_ID,
                        new EncryptedSecret(setting.pskCiphertext(), setting.pskNonce(), setting.pskKeyId()));
            } catch (RuntimeException e) {
                // 主密钥换了 / 密文被改：不能拿空密钥去请求身份源（那会变成"票据无效"，误导排障），
                // 也不能让整个进程起不来。标记为不可用，由 configured() 兜住。
                secretUsable = false;
                log.warn("[sso] 共享密钥解密失败，统一登录已停用：{}", e.getMessage());
            }
        }
        return new SsoEffectiveConfig(
                setting.enabled(),
                nullToEmpty(setting.verifyUrl()),
                secret,
                setting.autoProvision(),
                nullToEmpty(setting.defaultLandingPath()).isEmpty() ? "/overview" : setting.defaultLandingPath(),
                properties.issuer(),
                properties.rateLimitPerMinute(),
                properties.rateLimitBurst(),
                properties.maxInflight(),
                SsoEffectiveConfig.Source.UI,
                secretUsable);
    }

    /** 当前是从界面生效，还是环境变量。 */
    public SsoEffectiveConfig.Source source() {
        return repository.find().map(s -> SsoEffectiveConfig.Source.UI).orElse(SsoEffectiveConfig.Source.ENV);
    }

    /** 界面那一行（设置页展示用；可能是空的）。 */
    public Optional<SsoSetting> uiSetting() {
        return repository.find();
    }

    private SsoEffectiveConfig fromEnv() {
        return new SsoEffectiveConfig(
                properties.enabled(),
                properties.verifyUrl(),
                properties.sharedSecret(),
                properties.autoProvision(),
                properties.defaultLandingPath(),
                properties.issuer(),
                properties.rateLimitPerMinute(),
                properties.rateLimitBurst(),
                properties.maxInflight(),
                SsoEffectiveConfig.Source.ENV,
                true);
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value.trim();
    }
}
