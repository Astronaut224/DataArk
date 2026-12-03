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
                   locked_until, last_login_at, created_at, updated_at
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
                                       failed_attempts, locked_until, last_login_at, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                user.id(), user.username(), user.displayName(), user.passwordHash(), user.role().name(),
                user.enabled() ? 1 : 0, user.failedAttempts(), text(user.lockedUntil()),
                text(user.lastLoginAt()), user.createdAt().toString(), user.updatedAt().toString());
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
                Instant.parse(rs.getString("updated_at")));
    }

    private static String text(Instant instant) {
        return instant == null ? null : instant.toString();
    }

    private static Instant instant(String value) {
        return value == null || value.isBlank() ? null : Instant.parse(value);
    }
}
