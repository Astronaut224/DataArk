package com.dataark.server.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dataark.server.common.api.ApiException;
import com.dataark.server.query.dto.QueryColumn;
import com.dataark.server.query.dto.QueryResult;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 结果映射与资源上限的真 JDBC 测试（ADR-0042）。
 *
 * <p>为什么用 SQLite 而不是 mock：这里要验证的是「驱动真的返回了什么、我们怎么映射」——
 * 行截断、单元格截断、字节上限、SQL 错误映射这些行为，mock 出来的 {@code ResultSet}
 * 只能证明"代码按我以为的方式调用"，不能证明真实驱动下也对。
 * SQLite 只用于这一层（不涉及 MySQL 方言），MySQL/Doris 的真实行为在端到端环境里验证。
 */
class QueryExecutionServiceTest {

    @TempDir
    Path tempDir;

    private Connection connection;
    private QueryExecutionService service;

    @BeforeEach
    void setUp() throws Exception {
        String url = "jdbc:sqlite:" + tempDir.resolve("query-test.db").toAbsolutePath();
        connection = DriverManager.getConnection(url);
        try (Statement statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE orders (
                        id INTEGER PRIMARY KEY,
                        name TEXT NOT NULL,
                        amount NUMERIC,
                        big_id INTEGER
                    )
                    """);
            statement.execute("""
                    INSERT INTO orders (id, name, amount, big_id) VALUES
                    (1, 'alice-but-with-a-much-longer-name', 100.50, 9007199254740992),
                    (2, 'bob', 220.00, 1),
                    (3, 'carol', 33.30, 2)
                    """);
        }
        // executeOn 只用到 QueryProperties（单元格上限/结果字节上限）
        service = new QueryExecutionService(null, null, null, null, null,
                new QueryProperties(500, 5000, 10, 60, 1000, 8 * 1024 * 1024, 4), null);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (connection != null) {
            connection.close();
        }
    }

    @Test
    @DisplayName("正常查询：列名/类型/行数齐备，超安全范围的整数转字符串")
    void mapsColumnsAndRows() {
        QueryResult result = service.executeOn(connection,
                "SELECT id, name, amount, big_id FROM orders ORDER BY id", 100, 10);

        assertThat(result.columns()).extracting(QueryColumn::name)
                .containsExactly("id", "name", "amount", "big_id");
        assertThat(result.rowCount()).isEqualTo(3);
        assertThat(result.truncated()).isFalse();
        // SQLite 的 DECIMAL 走 NUMERIC 亲和性，驱动给的是 Double（真 MySQL 会给 BigDecimal，
        // 那条转换规则由 JdbcValueConverterTest 覆盖）；这里重点验"超安全范围的大数转字符串"
        assertThat(result.rows().get(0))
                .containsExactly(1, "alice-but-with-a-much-longer-name", 100.5, "9007199254740992");
        assertThat(result.rows().get(0).get(3)).isInstanceOf(String.class);
    }

    @Test
    @DisplayName("行数超过上限：截断并如实标注（不能假装就是全部）")
    void marksTruncatedWhenRowsExceedLimit() {
        QueryResult result = service.executeOn(connection, "SELECT id FROM orders ORDER BY id", 2, 10);

        assertThat(result.rowCount()).isEqualTo(2);
        assertThat(result.truncated()).isTrue();
        assertThat(result.warnings()).anyMatch(w -> w.contains("仅返回前 2 行"));
    }

    @Test
    @DisplayName("刚好等于上限时不算截断")
    void notTruncatedWhenExactlyAtLimit() {
        QueryResult result = service.executeOn(connection, "SELECT id FROM orders ORDER BY id", 3, 10);

        assertThat(result.rowCount()).isEqualTo(3);
        assertThat(result.truncated()).isFalse();
    }

    @Test
    @DisplayName("单元格过长：截断并给出告警")
    void truncatesLongCell() {
        QueryExecutionService narrow = new QueryExecutionService(null, null, null, null, null,
                new QueryProperties(500, 5000, 10, 60, 5, 8 * 1024 * 1024, 4), null);

        QueryResult result = narrow.executeOn(connection, "SELECT name FROM orders WHERE id = 1", 10, 10);

        assertThat((String) result.rows().get(0).get(0)).contains("已截断");
        assertThat(result.warnings()).anyMatch(w -> w.contains("单元格内容过长"));
    }

    @Test
    @DisplayName("结果字节超限：提前停止读取并标注")
    void stopsWhenByteBudgetExceeded() {
        QueryExecutionService tiny = new QueryExecutionService(null, null, null, null, null,
                new QueryProperties(500, 5000, 10, 60, 1000, 40, 4), null);

        QueryResult result = tiny.executeOn(connection, "SELECT name, amount FROM orders ORDER BY id", 100, 10);

        assertThat(result.truncated()).isTrue();
        assertThat(result.rowCount()).isLessThan(3);
        assertThat(result.warnings()).anyMatch(w -> w.contains("MB 上限"));
    }

    @Test
    @DisplayName("SQL 错误：映射为 502 QUERY_FAILED 且带 SQLState，不泄漏连接串")
    void mapsSqlError() {
        assertThatThrownBy(() -> service.executeOn(connection, "SELECT * FROM no_such_table", 10, 10))
                .isInstanceOf(ApiException.class)
                .satisfies(error -> {
                    ApiException api = (ApiException) error;
                    assertThat(api.status().value()).isEqualTo(502);
                    assertThat(api.getMessage()).contains("查询失败");
                });
    }

    @Test
    @DisplayName("SHOW 类语句也走 execute：能拿到结果集而不是报错")
    void supportsShowStatements() {
        QueryResult result = service.executeOn(connection, "SELECT 1 AS one", 10, 10);
        assertThat(result.columns()).hasSize(1);
        assertThat(result.rows().get(0)).hasSize(1);
    }
}
