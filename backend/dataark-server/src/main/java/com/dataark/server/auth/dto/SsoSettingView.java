package com.dataark.server.auth.dto;

import java.time.Instant;

/**
 * 统一登录设置视图（供运维界面渲染）。
 *
 * <p>**永不回显密钥明文**：只回 {@code pskConfigured}（是否已配置）。
 * 这是"密钥只写不读"的落地——界面能判断"有没有配"，但拿不到值。
 *
 * @param source            当前生效来源：`UI`（界面已接管）/ `ENV`（环境变量）
 * @param pskDecryptFailed  密文解不开（通常是换了主密钥），界面要提示重新录入
 */
public record SsoSettingView(
        boolean enabled,
        String verifyUrl,
        boolean pskConfigured,
        boolean pskDecryptFailed,
        boolean autoProvision,
        String defaultLandingPath,
        String source,
        String updatedBy,
        Instant updatedAt) {
}
