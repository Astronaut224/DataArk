package com.dataark.server.auth.sso;

/**
 * 统一登录的**生效**配置（界面优先，环境变量兜底）与它的来源。
 *
 * <p>为什么要单独一层：{@link SsoProperties} 是启动期绑定不可变的，而这个功能的开关与密钥
 * 需要**保存即生效、不重启**。所以请求路径上读的是本对象，由 {@link SsoConfigProvider} 解析。
 *
 * @param source 本次配置来自界面还是环境变量（界面/运维排障时最想知道的一件事）
 * @param secretUsable 密钥能否解密。主密钥更换后旧密文解不开，此时 SSO 必须停用而不是拿空密钥去请求
 */
public record SsoEffectiveConfig(
        boolean enabled,
        String verifyUrl,
        String sharedSecret,
        boolean autoProvision,
        String defaultLandingPath,
        String issuer,
        int rateLimitPerMinute,
        int rateLimitBurst,
        int maxInflight,
        Source source,
        boolean secretUsable) {

    public enum Source {
        /** 未在界面保存过，取环境变量/配置文件。 */
        ENV,
        /** 界面已接管配置。 */
        UI
    }

    /**
     * 是否真的可用：开关打开 + 验票地址非空 + 密钥可用且非空。
     *
     * <p>缺任一都视为未启用——而不是"尽力而为"，否则一个配了一半的环境会把登录失败伪装成
     * "票据无效"，排障方向会被带偏。
     */
    public boolean configured() {
        return enabled && secretUsable && !verifyUrl.isBlank() && !sharedSecret.isBlank();
    }
}
