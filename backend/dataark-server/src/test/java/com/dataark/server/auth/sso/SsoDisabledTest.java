package com.dataark.server.auth.sso;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.api.ErrorCodes;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 配置不完整 / 未启用时的行为（纯单元测试，不启 Spring 上下文）。
 *
 * <p>为什么不走接口测试：这条分支在 {@link SsoLoginService#exchange} 的最前面，
 * 与数据库、HTTP 都无关；起一套上下文只为断言一个 503 是浪费。
 * 反过来，"开关关掉时绝不能出站请求"这件事必须验证——否则一个关着功能的现场
 * 会因为地址没配而每次登录都去连一个空地址，把"未启用"伪装成"服务不可用"。
 */
class SsoDisabledTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    /** 用子类注入"当前配置"，避免为一条分支去搭数据库。 */
    private SsoConfigProvider providerReturning(SsoEffectiveConfig config) {
        return new SsoConfigProvider(null, null, null) {
            @Override
            public SsoEffectiveConfig current() {
                return config;
            }
        };
    }

    private SsoEffectiveConfig config(boolean enabled, String url, String secret, boolean secretUsable) {
        return new SsoEffectiveConfig(enabled, url, secret, true, "/overview", "znws",
                300, 50, 8, SsoEffectiveConfig.Source.ENV, secretUsable);
    }

    @Test
    @DisplayName("enabled=false：503 SSO_DISABLED，且不发起任何出站请求")
    void disabledIsServiceUnavailable() {
        SsoEffectiveConfig off = config(false, "http://127.0.0.1:1/api/sso/verify", "x".repeat(40), true);
        CountingVerifier verifier = new CountingVerifier(objectMapper);
        SsoLoginService service = new SsoLoginService(providerReturning(off), verifier,
                new SsoRateLimiter(new SsoProperties(true, "http://x", "x".repeat(40), true,
                        "/overview", "znws", 300, 50, 8)),
                null, new com.dataark.server.common.audit.AuditLogRepository(null));

        assertThatThrownBy(() -> service.exchange("any-ticket"))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> {
                    ApiException api = (ApiException) e;
                    assertThat(api.code()).isEqualTo(ErrorCodes.SSO_DISABLED);
                    assertThat(api.status().value()).isEqualTo(503);
                });
        assertThat(verifier.calls).isZero();
    }

    @Test
    @DisplayName("密钥解不开（主密钥换过）：同样视为不可用，且不拿空密钥去请求身份源")
    void undecryptableSecretIsNotConfigured() {
        SsoEffectiveConfig broken = config(true, "http://127.0.0.1:1/api/sso/verify", "", false);
        assertThat(broken.configured()).isFalse();

        CountingVerifier verifier = new CountingVerifier(objectMapper);
        SsoLoginService service = new SsoLoginService(providerReturning(broken), verifier,
                new SsoRateLimiter(new SsoProperties(true, "http://x", "x".repeat(40), true,
                        "/overview", "znws", 300, 50, 8)),
                null, new com.dataark.server.common.audit.AuditLogRepository(null));

        assertThatThrownBy(() -> service.exchange("any-ticket"))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo(ErrorCodes.SSO_DISABLED));
        assertThat(verifier.calls).isZero();
    }

    @Test
    @DisplayName("缺共享密钥：同样视为未启用（配一半不能尽力而为）")
    void halfConfiguredIsDisabled() {
        assertThat(config(true, "http://127.0.0.1:1/api/sso/verify", "", true).configured()).isFalse();
        assertThat(config(true, "", "x".repeat(40), true).configured()).isFalse();
        assertThat(config(true, "http://127.0.0.1:1/api/sso/verify", "x".repeat(40), true).configured()).isTrue();
    }

    @Test
    @DisplayName("落地页归一化：站内相对路径放行，其余一律回落")
    void landingNormalization() {
        assertThat(ZnwsTicketVerifier.normalizeLandingPath("/tasks", "/overview")).isEqualTo("/tasks");
        assertThat(ZnwsTicketVerifier.normalizeLandingPath(null, "/overview")).isEqualTo("/overview");
        assertThat(ZnwsTicketVerifier.normalizeLandingPath("", "/overview")).isEqualTo("/overview");
        for (String bad : new String[] {"https://evil.example.com", "//evil.example.com",
                "/a/../b", "javascript:alert(1)", "/x\ny", "tasks", "/a\\b"}) {
            assertThat(ZnwsTicketVerifier.normalizeLandingPath(bad, "/overview"))
                    .as("应回落：%s", bad).isEqualTo("/overview");
        }
    }

    @Test
    @DisplayName("令牌桶：突发耗尽后拒绝；释放后许可不泄漏")
    void rateLimiterBehaviour() {
        SsoProperties properties = new SsoProperties(
                true, "http://x/api/sso/verify", "x".repeat(40), true,
                "/overview", "znws", 1, 2, 2);
        SsoRateLimiter limiter = new SsoRateLimiter(properties);

        assertThat(limiter.tryAcquire()).isTrue();
        assertThat(limiter.tryAcquire()).isTrue();
        limiter.release();
        limiter.release();
        // 桶被抽干（补充速率 1/分钟可忽略），但许可必须已经全部还回来
        assertThat(limiter.tryAcquire()).isFalse();
        assertThat(limiter.availableInflight()).isEqualTo(2);

        limiter.reset();
        assertThat(limiter.tryAcquire()).isTrue();
        limiter.release();
    }

    /** 只用来统计"有没有真的发出请求"。 */
    private static final class CountingVerifier extends ZnwsTicketVerifier {
        int calls;

        CountingVerifier(ObjectMapper objectMapper) {
            super(objectMapper);
        }

        @Override
        public ExternalIdentity verify(SsoEffectiveConfig config, String ticket) {
            calls++;
            return super.verify(config, ticket);
        }
    }
}
