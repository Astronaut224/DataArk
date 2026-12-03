package com.dataark.server.auth;

import java.time.Instant;

/**
 * 用户记录（B12）。
 *
 * <p>{@code passwordHash} 是 BCrypt 哈希，**任何视图都不得外泄**（见 ADR-0020 与脱敏测试）。
 *
 * @param lockedUntil    连续失败达阈值后的锁定截止时间；为空表示未锁定
 * @param failedAttempts 连续失败次数（成功登录后清零）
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
        Instant updatedAt) {

    /** 对外视图：不含哈希。 */
    public UserView toView() {
        return new UserView(id, username, displayName, role.name(), enabled, lastLoginAt);
    }

    /** 对外视图（永不包含密码哈希）。 */
    public record UserView(
            String id,
            String username,
            String displayName,
            String role,
            boolean enabled,
            Instant lastLoginAt) {
    }
}
