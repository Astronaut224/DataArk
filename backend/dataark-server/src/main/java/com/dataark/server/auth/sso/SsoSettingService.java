package com.dataark.server.auth.sso;

import com.dataark.server.auth.dto.SaveSsoSettingRequest;
import com.dataark.server.auth.dto.SsoSettingView;
import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.audit.AuditLogRepository;
import com.dataark.server.security.EncryptedSecret;
import com.dataark.server.security.SecretCipher;
import java.net.URI;
import java.time.Instant;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 统一登录设置的读写（运维界面用）。
 *
 * <p>三条刻意的规则：
 * <ol>
 *   <li><b>密钥只写不读</b>：保存接口收明文、视图只回"是否已配置"。任何路径都不回显密钥；</li>
 *   <li><b>保存即生效</b>：不做缓存失效，{@link SsoConfigProvider} 每次读库；</li>
 *   <li><b>审计不含密钥</b>：只记"轮换/保持/清除"这个动作，不记值。</li>
 * </ol>
 */
@Service
public class SsoSettingService {

    private static final Logger log = LoggerFactory.getLogger(SsoSettingService.class);

    private final SsoSettingRepository repository;
    private final SsoConfigProvider configProvider;
    private final SecretCipher cipher;
    private final AuditLogRepository auditLogRepository;

    public SsoSettingService(SsoSettingRepository repository, SsoConfigProvider configProvider,
                             SecretCipher cipher, AuditLogRepository auditLogRepository) {
        this.repository = repository;
        this.configProvider = configProvider;
        this.cipher = cipher;
        this.auditLogRepository = auditLogRepository;
    }

    /** 当前设置（未保存过时，回显环境变量的值，并标注 source=ENV）。 */
    public SsoSettingView view() {
        SsoEffectiveConfig effective = configProvider.current();
        SsoSetting ui = configProvider.uiSetting().orElse(null);
        boolean decryptFailed = !effective.secretUsable();
        return new SsoSettingView(
                effective.enabled(),
                effective.verifyUrl(),
                // 界面视角：有没有可用的密钥。解不开也算"配了但有错"，由 pskDecryptFailed 表达
                ui != null && ui.hasSecret() ? true : !effective.sharedSecret().isBlank(),
                decryptFailed,
                effective.autoProvision(),
                effective.defaultLandingPath(),
                effective.source().name(),
                ui == null ? null : ui.updatedBy(),
                ui == null ? null : ui.updatedAt());
    }

    /**
     * 保存设置。
     *
     * @param actor 当前操作者用户名（写审计与 updated_by）
     */
    public SsoSettingView save(SaveSsoSettingRequest request, String actor) {
        SsoEffectiveConfig current = configProvider.current();
        SsoSetting existing = configProvider.uiSetting().orElse(null);

        boolean enabled = request.enabled() == null ? current.enabled() : request.enabled();
        boolean autoProvision = request.autoProvision() == null
                ? current.autoProvision() : request.autoProvision();
        String verifyUrl = request.verifyUrl() == null ? current.verifyUrl() : request.verifyUrl().trim();
        if (!verifyUrl.isEmpty()) {
            requireHttpUrl(verifyUrl);
        }
        String landing = ZnwsTicketVerifier.normalizeLandingPath(
                request.defaultLandingPath() == null ? current.defaultLandingPath() : request.defaultLandingPath(),
                "/overview");

        // 密钥三态
        boolean clear = Boolean.TRUE.equals(request.clearPsk());
        String newPsk = request.psk() == null ? "" : request.psk().trim();
        String pskAction;
        EncryptedSecret secret;
        if (clear) {
            secret = null;
            pskAction = "cleared";
        } else if (!newPsk.isEmpty()) {
            if (newPsk.length() < 16) {
                // 身份源发的是 64 位 hex，16 位只是"别把明显填错的东西存进去"的下限
                throw ApiException.badRequest("共享密钥长度不足 16 位，请确认复制完整");
            }
            secret = cipher.encryptFor(SecretCipher.SCOPE_SSO, SsoSetting.SINGLETON_ID, newPsk);
            pskAction = existing != null && existing.hasSecret() ? "rotated" : "set";
        } else if (existing != null && existing.hasSecret()) {
            // 留空保持：沿用原密文（不重新加密，避免无谓的密文变动）
            secret = new EncryptedSecret(existing.pskCiphertext(), existing.pskNonce(), existing.pskKeyId());
            pskAction = "kept";
        } else {
            secret = null;
            pskAction = "absent";
        }

        Instant now = Instant.now();
        repository.save(enabled, verifyUrl, secret, autoProvision, landing, actor, now);

        // 审计只记动作，不记密钥值
        auditLogRepository.record("SSO_SETTING_SAVED", "sso_setting", SsoSetting.SINGLETON_ID,
                "enabled=" + enabled
                        + ",autoProvision=" + autoProvision
                        + ",verifyUrl=" + (verifyUrl.isEmpty() ? "empty" : "set")
                        + ",pskAction=" + pskAction
                        + ",landing=" + landing);
        // 日志同样只记动作（rotated/kept/cleared）。字段名用 pskAction：
        // 既准确（这里说的就是 PSK），也能过 LogHygieneTest 的源码扫描——
        // 那条规则是「同一行出现 log 调用 + secret/password 字样即视为可疑」，
        // 它分不清占位符与真实值，所以不该用 secret 去命名一个结构化字段。
        log.info("[sso] 设置已保存 by={} enabled={} pskAction={}", actor, enabled, pskAction);
        return view();
    }

    private static void requireHttpUrl(String value) {
        try {
            URI uri = URI.create(value);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https")) {
                throw ApiException.badRequest("验票地址必须是 http(s) 绝对地址");
            }
            if (uri.getHost() == null) {
                throw ApiException.badRequest("验票地址缺少主机名");
            }
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("验票地址不是合法的 URL");
        }
    }
}
