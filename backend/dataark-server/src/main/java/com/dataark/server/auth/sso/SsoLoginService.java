package com.dataark.server.auth.sso;

import com.dataark.server.auth.AuthService;
import com.dataark.server.auth.dto.SsoLoginResult;
import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.api.ErrorCodes;
import com.dataark.server.common.audit.AuditLogRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * 统一登录换票的编排：配置检查 → 限流 → 验票 → 账号映射 → 落地页。
 *
 * <p>刻意做薄：**账号与角色的事全在 {@link AuthService#loginBySso}**（那里能复用
 * {@code validateUsername}、{@code encoder}、{@code sessionStore}、审计，且是包级可见的）。
 * 本类只管"外部世界"那一半：配置、限流、HTTP、落地页归一。
 *
 * <p>配置每次读 {@link SsoConfigProvider}（界面保存即生效，不重启）。顺序也要紧：
 * 先检查配置再限流——未启用时不该消耗令牌，否则一个关了功能的环境会把 429 当成首个错误报给用户。
 */
@Service
public class SsoLoginService {

    private static final Logger log = LoggerFactory.getLogger(SsoLoginService.class);

    private final SsoConfigProvider configProvider;
    private final ZnwsTicketVerifier verifier;
    private final SsoRateLimiter rateLimiter;
    private final AuthService authService;
    private final AuditLogRepository auditLogRepository;

    public SsoLoginService(SsoConfigProvider configProvider, ZnwsTicketVerifier verifier,
                           SsoRateLimiter rateLimiter, AuthService authService,
                           AuditLogRepository auditLogRepository) {
        this.configProvider = configProvider;
        this.verifier = verifier;
        this.rateLimiter = rateLimiter;
        this.authService = authService;
        this.auditLogRepository = auditLogRepository;
    }

    /**
     * 消费一次性票据并签发本系统会话。
     *
     * @throws ApiException 503 未启用 / 429 限流 / 401 票据无效 / 502 上游异常 / 403 账号侧拒绝
     */
    public SsoLoginResult exchange(String ticket) {
        SsoEffectiveConfig config = configProvider.current();
        if (!config.configured()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, ErrorCodes.SSO_DISABLED,
                    "统一登录未启用或配置不完整，请在「运维中心 → 统一登录」检查配置，或使用账号密码登录");
        }
        if (!rateLimiter.tryAcquire()) {
            // 公开接口的拒绝必须留痕：否则"突然全都登不进来"时无从判断是限流还是上游挂了
            auditLogRepository.recordFailure("SSO_LOGIN_FAILED", "user", null, "reason=RATE_LIMITED");
            log.warn("[sso] 换票被限流（issuer={}）", config.issuer());
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, ErrorCodes.SSO_RATE_LIMITED,
                    "统一登录请求过于频繁，请稍后重试");
        }
        try {
            ExternalIdentity identity = verifier.verify(config, ticket);
            AuthService.LoginResult result = authService.loginBySso(identity, config.autoProvision());
            // 落地页只认服务端归一化结果：claims 来自外部，必须当作不可信输入
            String landing = ZnwsTicketVerifier.normalizeLandingPath(
                    identity.landingPath(), config.defaultLandingPath());
            return new SsoLoginResult(result.token(), result.expiresAt(), result.user(), landing);
        } finally {
            // 漏一次 release，许可会被永久吃掉，最终所有登录都 429（且只能靠重启恢复）
            rateLimiter.release();
        }
    }
}
