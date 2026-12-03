package com.dataark.server.common.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.UncategorizedSQLException;

/**
 * 唯一约束识别测试。
 *
 * <p>为什么单独测：SQLite 的唯一冲突在 Spring 里可能变成 {@code UncategorizedSQLException}
 * （SQL state 为 null），如果只按异常类型判断，会把「server-id 冲突」报成 500。
 */
class ConstraintViolationMappingTest {

    @Test
    @DisplayName("SQLite 唯一冲突（UncategorizedSQLException）被识别为唯一冲突")
    void detectsSqliteUniqueViolation() {
        UncategorizedSQLException exception = new UncategorizedSQLException(
                "UPDATE", "UPDATE sync_task SET server_id = ?", new SQLException(
                "[SQLITE_CONSTRAINT_UNIQUE] A UNIQUE constraint failed "
                        + "(UNIQUE constraint failed: sync_task.server_id)", null, 19));

        assertThat(ApiExceptionHandler.isUniqueViolation(exception)).isTrue();
    }

    @Test
    @DisplayName("MySQL 风格的 Duplicate entry 也能识别")
    void detectsMysqlDuplicateEntry() {
        IllegalStateException exception = new IllegalStateException(
                "Duplicate entry '5400-5404' for key 'ux_sync_task_server_id'");

        assertThat(ApiExceptionHandler.isUniqueViolation(exception)).isTrue();
    }

    @Test
    @DisplayName("非唯一约束错误不误判（避免把内部错误谎报成 409）")
    void doesNotMisclassifyOtherErrors() {
        assertThat(ApiExceptionHandler.isUniqueViolation(
                new IllegalStateException("NOT NULL constraint failed: sync_task.name"))).isFalse();
        assertThat(ApiExceptionHandler.isUniqueViolation(new IllegalStateException("timeout"))).isFalse();
        assertThat(ApiExceptionHandler.isUniqueViolation(null)).isFalse();
    }
}
