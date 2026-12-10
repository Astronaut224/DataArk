package com.dataark.server.auth;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 用户持久化（B12）。 */
@Repository
public class UserRepository {

    private static final String SELECT_BASE = """
            SELECT id, username, display_name, password_hash, role, enabled, failed_attempts,
                   locked_until, last_login_at, created_at, updated_at,
                   sso_login_allowed, source
              FROM sync_user
            """;

    private final JdbcTemplate jdbcTemplate;

    public UserRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public Optional<AuthUser> findByUsername(String username) {
        return jdbcTemplate.query(SELECT_BASE + " WHERE username = ?", (rs, n) -> map(rs), username)
                .stream().findFirst();
    }

    /**
     * 按登录名查找，**大小写不敏感**（统一登录对齐用）。
     *
     * <p>为什么不直接用 {@link #findByUsername}：`ux_sync_user_username` 是**二进制精确**唯一索引，
     * 而初始管理员名来自环境变量（`dataark.security.admin-username`，未强制小写）。若库里存的是
     * `Admin`、身份源给的是 `admin`，精确匹配会"查不到"，于是自动建号再插一条 `admin`——
     * 唯一索引不会拦（二进制不等），结果同一个人的两个账号分属不同角色。用 `lower()` 对齐可以
     * 一次性堵住这个"仅大小写不同"的重号。
     *
     * <p>代价是用不上索引；用户表规模是几十到几百行，全表扫的成本可以忽略。
     */
    public Optional<AuthUser> findByUsernameIgnoreCase(String username) {
        if (username == null || username.isBlank()) {
            return Optional.empty();
        }
        return jdbcTemplate.query(SELECT_BASE + " WHERE lower(username) = lower(?)", (rs, n) -> map(rs), username)
                .stream().findFirst();
    }

    public Optional<AuthUser> findById(String id) {
        return jdbcTemplate.query(SELECT_BASE + " WHERE id = ?", (rs, n) -> map(rs), id)
                .stream().findFirst();
    }

    public List<AuthUser> findAll() {
        return jdbcTemplate.query(SELECT_BASE + " ORDER BY created_at", (rs, n) -> map(rs));
    }

    public long count() {
        Long value = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM sync_user", Long.class);
        return value == null ? 0 : value;
    }

    public void insert(AuthUser user) {
        jdbcTemplate.update("""
                INSERT INTO sync_user (id, username, display_name, password_hash, role, enabled,
                                       failed_attempts, locked_until, last_login_at, created_at, updated_at,
                                       sso_login_allowed, source)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                user.id(), user.username(), user.displayName(), user.passwordHash(), user.role().name(),
                user.enabled() ? 1 : 0, user.failedAttempts(), text(user.lockedUntil()),
                text(user.lastLoginAt()), user.createdAt().toString(), user.updatedAt().toString(),
                user.ssoLoginAllowed() ? 1 : 0, user.source());
    }

    public void updateLoginSuccess(String id, Instant now) {
        jdbcTemplate.update("""
                UPDATE sync_user
                   SET failed_attempts = 0, locked_until = NULL, last_login_at = ?, updated_at = ?
                 WHERE id = ?
                """, now.toString(), now.toString(), id);
    }

    public void updateLoginFailure(String id, int failedAttempts, Instant lockedUntil, Instant now) {
        jdbcTemplate.update("""
                UPDATE sync_user
                   SET failed_attempts = ?, locked_until = ?, updated_at = ?
                 WHERE id = ?
                """, failedAttempts, text(lockedUntil), now.toString(), id);
    }

    public void updatePassword(String id, String passwordHash, Instant now) {
        jdbcTemplate.update("""
                UPDATE sync_user
                   SET password_hash = ?, failed_attempts = 0, locked_until = NULL, updated_at = ?
                 WHERE id = ?
                """, passwordHash, now.toString(), id);
    }

    /**
     * 用户管理（SSO 白名单 / 角色 / 启停）：只更新传入的字段由上层决定，这里一次性覆盖这四项。
     *
     * <p>为什么不用动态 SQL：这四项在调用方已经合并成完整值（PATCH 语义在 service 层收敛），
     * 动态拼 SQL 只会多一处容易漏转义的地方。
     */
    public void updateProfile(String id, String displayName, Role role, boolean enabled,
                              boolean ssoLoginAllowed, Instant now) {
        jdbcTemplate.update("""
                UPDATE sync_user
                   SET display_name = ?, role = ?, enabled = ?, sso_login_allowed = ?, updated_at = ?
                 WHERE id = ?
                """,
                displayName, role.name(), enabled ? 1 : 0, ssoLoginAllowed ? 1 : 0,
                now.toString(), id);
    }

    /**
     * 除指定用户外，还有几个**可用**的 ADMIN。
     *
     * <p>「最后一个管理员」护栏用：停用或降级一个 ADMIN 之前先问一句，返回 0 就必须拒绝，
     * 否则没人能再管理用户（会话在内存里，重启也不会自动恢复一个可用管理员）。
     */
    public long countOtherEnabledAdmins(String excludeId) {
        Long value = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM sync_user
                 WHERE enabled = 1 AND role = 'ADMIN' AND id <> ?
                """, Long.class, excludeId);
        return value == null ? 0 : value;
    }

    private static AuthUser map(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new AuthUser(
                rs.getString("id"),
                rs.getString("username"),
                rs.getString("display_name"),
                rs.getString("password_hash"),
                Role.valueOf(rs.getString("role")),
                rs.getInt("enabled") == 1,
                rs.getInt("failed_attempts"),
                instant(rs.getString("locked_until")),
                instant(rs.getString("last_login_at")),
                Instant.parse(rs.getString("created_at")),
                Instant.parse(rs.getString("updated_at")),
                rs.getInt("sso_login_allowed") == 1,
                rs.getString("source"));
    }

    private static String text(Instant instant) {
        return instant == null ? null : instant.toString();
    }

    private static Instant instant(String value) {
        return value == null || value.isBlank() ? null : Instant.parse(value);
    }
}
