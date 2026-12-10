package com.dataark.server.auth.sso;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 统一登录（znws ticket 模式）配置。
 *
 * <p>为什么默认**关闭**：这是一个"能把人放进系统"的能力，未配置时必须是 fail-closed
 * （`configured()` 同时要求开关打开 + 验票地址 + 共享密钥齐备）。
 *
 * <p>为什么 `autoProvision` 默认**开启**：本平台没有用户管理页面时（见
 * docs/SSO-P0-TASKS.md §6.10），关掉自动建号等于"新人一个都进不来"——而自动建号只能建
 * 只读账号、且不会绑定到任何既有账号，冒不了名。要求"先审批再开通"的现场把它设成 false 即可。
 *
 * @param verifyUrl           身份源「接入信息」里的验票地址，例如 {@code http://<idp>/api/sso/verify}
 * @param sharedSecret        该系统的共享密钥（PSK），只在后端使用，绝不进前端
 * @param defaultLandingPath  claims 没带 landing_path 时的落地页（必须是站内相对路径）
 * @param issuer              身份源标识，写进审计与日志，便于将来接第二个身份源
 * @param rateLimitPerMinute  全局令牌桶稳态速率（公开接口必须限流，见方案 S2）
 * @param rateLimitBurst      允许的突发量
 * @param maxInflight         同时在飞的验票请求数上限（每笔最长 5s，用于封顶线程占用）
 */
@ConfigurationProperties(prefix = "dataark.sso")
public record SsoProperties(
        Boolean enabled,
        String verifyUrl,
        String sharedSecret,
        Boolean autoProvision,
        String defaultLandingPath,
        String issuer,
        Integer rateLimitPerMinute,
        Integer rateLimitBurst,
        Integer maxInflight) {

    public SsoProperties {
        enabled = enabled != null && enabled;
        verifyUrl = verifyUrl == null ? "" : verifyUrl.trim();
        sharedSecret = sharedSecret == null ? "" : sharedSecret.trim();
        autoProvision = autoProvision == null || autoProvision;
        defaultLandingPath = defaultLandingPath == null || defaultLandingPath.isBlank()
                ? "/overview" : defaultLandingPath.trim();
        issuer = issuer == null || issuer.isBlank() ? "znws" : issuer.trim();
        rateLimitPerMinute = rateLimitPerMinute == null || rateLimitPerMinute <= 0 ? 300 : rateLimitPerMinute;
        rateLimitBurst = rateLimitBurst == null || rateLimitBurst <= 0 ? 50 : rateLimitBurst;
        maxInflight = maxInflight == null || maxInflight <= 0 ? 8 : maxInflight;
    }

    /**
     * 是否真的可用。
     *
     * <p>三件事都要成立：开关打开、验票地址非空、共享密钥非空。缺任一就整体视为未启用——
     * 而不是"尽力而为"，否则一个配了一半的环境会把登录失败伪装成"票据无效"，排障方向会被带偏。
     */
    public boolean configured() {
        return enabled && !verifyUrl.isBlank() && !sharedSecret.isBlank();
    }
}
