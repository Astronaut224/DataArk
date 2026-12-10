package com.dataark.server.auth;

import java.time.Instant;

/**
 * 用户记录（B12 / SSO）。
 *
 * <p>{@code passwordHash} 是 BCrypt 哈希，**任何视图都不得外泄**（见 ADR-0020 与脱敏测试）。
 *
 * @param lockedUntil    连续失败达阈值后的锁定截止时间；为空表示未锁定
 * @param failedAttempts 连续失败次数（成功登录后清零）
 * @param ssoLoginAllowed 是否允许通过统一登录（SSO）进入。**默认 false**：
 *        存量账号升级后一律不能免登，必须管理员显式放行——否则两台系统的用户名撞名
 *        会直接变成权限泄漏（见 docs/SSO-INTEGRATION-PLAN.md §6.6.1）
 * @param source         账号来源：{@link #SOURCE_PASSWORD} 人工创建 / {@link #SOURCE_SSO}
 *        统一登录自动创建。仅作事实记录，界面上只读
 */
public record AuthUser(
        String id,
        String username,
        String displayName,
        String passwordHash,
        Role role,
        boolean enabled,
        int failedAttempts,
        Instant lockedUntil,
        Instant lastLoginAt,
        Instant createdAt,
        Instant updatedAt,
        boolean ssoLoginAllowed,
        String source) {

    /** 人工创建的账号（初始管理员、用户管理页面新建）。 */
    public static final String SOURCE_PASSWORD = "password";
    /** 统一登录首次进入时自动创建的只读账号。 */
    public static final String SOURCE_SSO = "sso";

    /** 对外视图：不含哈希。 */
    public UserView toView() {
        return new UserView(id, username, displayName, role.name(), enabled, lastLoginAt,
                ssoLoginAllowed, source);
    }

    /** 对外视图（永不包含密码哈希）。 */
    public record UserView(
            String id,
            String username,
            String displayName,
            String role,
            boolean enabled,
            Instant lastLoginAt,
            boolean ssoLoginAllowed,
            String source) {
    }
}
