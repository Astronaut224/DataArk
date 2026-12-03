package com.dataark.server.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dataark.server.common.api.ApiException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 只读守卫单测（ADR-0042）。
 *
 * <p>这一组用例守的是两条相反方向的错误：
 * <ul>
 *   <li><b>漏杀</b>：写语句、多语句、可执行注释、{@code INTO OUTFILE} 被放过去 —— 安全事故；</li>
 *   <li><b>误杀</b>：字符串/注释/列名里出现 {@code delete}、{@code update} 等词被拒绝 —— 功能废掉。</li>
 * </ul>
 * 两类都必须在纯函数层就测清楚，因为它是唯一"不依赖数据库"的防线。
 */
class SqlReadOnlyGuardTest {

    @ParameterizedTest
    @DisplayName("放行：常见只读形态")
    @ValueSource(strings = {
            "SELECT 1",
            "select id, name from orders where id = 1",
            "  SELECT * FROM t LIMIT 10;  ",
            "WITH x AS (SELECT 1) SELECT * FROM x",
            "SHOW TABLES",
            "SHOW CREATE TABLE `orders`",
            "DESC orders",
            "describe `ark_demo`.`orders`",
            "EXPLAIN SELECT * FROM orders",
            "SELECT * FROM orders WHERE name = 'delete me'",
            "SELECT * FROM orders /* drop table 的注释 */ WHERE id > 0",
            "SELECT * FROM orders -- DELETE FROM orders\n WHERE id = 1",
            "SELECT * FROM orders WHERE note = 'it''s fine'",
            "(SELECT 1) UNION (SELECT 2)",
            "SELECT `update`, `delete` FROM t",
    })
    void allowsReadOnlyForms(String sql) {
        assertThat(SqlReadOnlyGuard.check(sql)).isNotBlank();
    }

    @ParameterizedTest
    @DisplayName("拒绝：写语句与危险构造")
    @ValueSource(strings = {
            "DELETE FROM orders",
            "delete from orders where id = 1",
            "UPDATE orders SET name = 'x'",
            "INSERT INTO orders VALUES (1)",
            "REPLACE INTO orders VALUES (1)",
            "DROP TABLE orders",
            "TRUNCATE TABLE orders",
            "ALTER TABLE orders ADD COLUMN c INT",
            "CREATE TABLE t (id INT)",
            "GRANT ALL ON *.* TO 'x'@'%'",
            "SET GLOBAL read_only = 0",
            "CALL some_proc()",
            "LOAD DATA INFILE '/tmp/x' INTO TABLE t",
            "SELECT * FROM t FOR UPDATE",
            "SELECT * FROM t LOCK IN SHARE MODE",
            "SELECT LOAD_FILE('/etc/passwd')",
            "SELECT * FROM t INTO OUTFILE '/tmp/x'",
            "EXPLAIN ANALYZE DELETE FROM t",
            "SELECT 1; DELETE FROM orders",
            "/*!50000 DROP TABLE orders */",
            "SELECT 1 /*!50000 ; DROP TABLE orders */",
    })
    void rejectsWritesAndDangerousConstructs(String sql) {
        // 拒绝的原因各不相同（首关键字不合法 / 多语句 / 危险构造 / 可执行注释），
        // 所以这里只断言"被拒且是 400"；具体文案由下面几个针对性用例覆盖
        assertThatThrownBy(() -> SqlReadOnlyGuard.check(sql))
                .isInstanceOf(ApiException.class)
                .satisfies(error -> assertThat(((ApiException) error).status().value()).isEqualTo(400));
    }

    @ParameterizedTest
    @DisplayName("写语句：明确告诉用户平台不提供写操作")
    @ValueSource(strings = {
            "DELETE FROM orders",
            "UPDATE orders SET name = 'x'",
            "INSERT INTO orders VALUES (1)",
            "DROP TABLE orders",
            "TRUNCATE TABLE orders",
    })
    void rejectsWritesWithClearMessage(String sql) {
        assertThatThrownBy(() -> SqlReadOnlyGuard.check(sql))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("只允许只读查询");
    }

    @Test
    @DisplayName("空语句与超长语句被拒")
    void rejectsBlankAndOversized() {
        assertThatThrownBy(() -> SqlReadOnlyGuard.check("   "))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("不能为空");
        String huge = "SELECT '" + "a".repeat(SqlReadOnlyGuard.MAX_SQL_LENGTH) + "'";
        assertThatThrownBy(() -> SqlReadOnlyGuard.check(huge))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("过长");
    }

    @Test
    @DisplayName("多语句：分号后还有内容才拒绝，末尾分号放行")
    void detectsMultipleStatements() {
        assertThat(SqlReadOnlyGuard.check("SELECT 1;")).isEqualTo("SELECT 1");
        assertThatThrownBy(() -> SqlReadOnlyGuard.check("SELECT 1; SELECT 2"))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("只允许单条语句");
        // 分号后只有注释：不算多语句
        assertThat(SqlReadOnlyGuard.check("SELECT 1; -- trailing comment")).isEqualTo("SELECT 1");
    }

    @Test
    @DisplayName("可执行注释被明确拒绝（说明原因，而不是笼统报错）")
    void rejectsExecutableComment() {
        assertThatThrownBy(() -> SqlReadOnlyGuard.check("SELECT 1 /*!50000 UNION SELECT 2 */"))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("可执行注释");
    }

    @Test
    @DisplayName("EXPLAIN ANALYZE 被拒：它会真的执行语句")
    void rejectsExplainAnalyze() {
        assertThatThrownBy(() -> SqlReadOnlyGuard.check("EXPLAIN ANALYZE SELECT * FROM t"))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("ANALYZE");
    }

    @Test
    @DisplayName("净化器：字符串/标识符/注释都被抹掉，其余代码保留")
    void sanitizeBlanksLiteralsAndComments() {
        assertThat(SqlReadOnlyGuard.sanitize("SELECT 'a b' FROM t -- c\nWHERE x = 1"))
                .doesNotContain("a b")
                .contains("SELECT")
                .contains("WHERE x = 1");
        assertThat(SqlReadOnlyGuard.sanitize("SELECT `col` FROM t")).doesNotContain("col");
        assertThat(SqlReadOnlyGuard.sanitize("SELECT \"x\" FROM t")).doesNotContain("\"x\"");
    }

    @Test
    @DisplayName("首个关键字识别会跳过前导括号与空白")
    void findsLeadingKeyword() {
        assertThat(SqlReadOnlyGuard.firstKeyword(" (( SELECT 1))")).isEqualTo("SELECT");
        assertThat(SqlReadOnlyGuard.firstKeyword("")).isNull();
    }
}
