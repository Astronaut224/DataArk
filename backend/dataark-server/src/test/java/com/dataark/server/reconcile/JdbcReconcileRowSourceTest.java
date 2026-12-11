package com.dataark.server.reconcile;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * SQL 构造测试：核对扫描必须**按组合键排序**。
 *
 * <p>原因：扫描带 {@code LIMIT maxKeys+1}。若两侧不排序，各取任意 N 行，
 * 截断后「缺失/多余」会报出大量假差异（真实 E2E 观察到 50/50），结论失去意义。
 */
class JdbcReconcileRowSourceTest {

    private static ReconcileRowSource.ScanRequest request(String predicate) {
        return new ReconcileRowSource.ScanRequest(
                null, null, "ods.orders", List.of("tenant_id", "id"),
                List.of("amount"), predicate, 1000);
    }

    @Test
    @DisplayName("按组合键排序（顺序与键列一致），并带截断探测的 LIMIT maxKeys+1")
    void ordersByKeyColumns() {
        String sql = JdbcReconcileRowSource.buildSql(request("id >= 1"), List.of("tenant_id", "id", "amount"));

        assertThat(sql).contains("ORDER BY `tenant_id`, `id`");
        assertThat(sql).contains("LIMIT 1001");
        assertThat(sql).startsWith("SELECT `tenant_id`, `id`, `amount` FROM ods.orders");
    }

    @Test
    @DisplayName("范围谓词原样进入 WHERE（谓词由规划器生成，已做注入防护）")
    void includesPredicate() {
        String sql = JdbcReconcileRowSource.buildSql(
                request("created_at >= '2026-11-01T00:00:00'"), List.of("id"));

        assertThat(sql).contains("WHERE created_at >= '2026-11-01T00:00:00'");
        assertThat(sql).doesNotContain("--");
    }

    @Test
    @DisplayName("无条件时不出现 WHERE")
    void omitsWhereWhenNoPredicate() {
        String sql = JdbcReconcileRowSource.buildSql(request(null), List.of("id"));

        assertThat(sql).doesNotContain("WHERE");
        assertThat(sql).contains("ORDER BY");
    }

    @Test
    @DisplayName("P4 金样：没有表达式的列，SQL 与改造前逐字符一致")
    void plainColumnsUnchanged() {
        String sql = JdbcReconcileRowSource.buildSql(request("id >= 1"),
                List.of("tenant_id", "id", "amount"));

        assertThat(sql).isEqualTo("SELECT `tenant_id`, `id`, `amount` FROM ods.orders"
                + " WHERE id >= 1 ORDER BY `tenant_id`, `id` LIMIT 1001");
    }

    @Test
    @DisplayName("P4：计算列用表达式投影，并以目标列名作别名（期望值由源库按同一快照算）")
    void computedColumnRendersExpression() {
        ReconcileRowSource.ScanRequest req = new ReconcileRowSource.ScanRequest(
                null, null, "shop.orders", List.of("id"),
                List.of("id", "c_amount"), "id >= 1", 500,
                java.util.Map.of("c_amount", "ROUND((`amount` / CAST(2 AS DECIMAL(12,4))), 2)"));

        String sql = JdbcReconcileRowSource.buildSql(req, List.of("id", "c_amount"));

        assertThat(sql).startsWith("SELECT `id`, ROUND((`amount` / CAST(2 AS DECIMAL(12,4))), 2) AS `c_amount` FROM shop.orders");
        // 只多了一个投影表达式，排序/截断/谓词行为不变
        assertThat(sql).contains("ORDER BY `id`");
        assertThat(sql).contains("LIMIT 501");
    }

    @Test
    @DisplayName("P4：表达式只作用于声明过的列，未声明的列仍走标识符")
    void expressionDoesNotLeakToOtherColumns() {
        ReconcileRowSource.ScanRequest req = new ReconcileRowSource.ScanRequest(
                null, null, "shop.orders", List.of("id"), List.of("id", "amount", "c_amount"),
                null, 10, java.util.Map.of("c_amount", "UPPER(`s1`)"));

        String sql = JdbcReconcileRowSource.buildSql(req, List.of("id", "amount", "c_amount"));

        assertThat(sql).startsWith("SELECT `id`, `amount`, UPPER(`s1`) AS `c_amount` FROM shop.orders");
        assertThat(sql).doesNotContain("WHERE");
    }

    @Test
    @DisplayName("P4：source 谓词 = (分片) AND (filter)，两者都加括号")
    void sourcePredicateCombinesFilter() {
        assertThat(ReconcileService.sourcePredicate("id >= 1 AND id < 100", "qty > 0 OR status = 'PAID'"))
                .isEqualTo("(id >= 1 AND id < 100) AND (qty > 0 OR status = 'PAID')");
    }

    @Test
    @DisplayName("P4 金样：没有 filter 时谓词逐字符不变（非 ETL 任务不受影响）")
    void sourcePredicateUnchangedWithoutFilter() {
        assertThat(ReconcileService.sourcePredicate("id >= 1 AND id < 100", null))
                .isEqualTo("id >= 1 AND id < 100");
        assertThat(ReconcileService.sourcePredicate("id >= 1", "  "))
                .isEqualTo("id >= 1");
    }

    @Test
    @DisplayName("组合键文本必须转义分隔符：不同键不能拼成同一个文本（否则核对静默漏报）")
    void keyTextEscapesDelimiterToAvoidCollision() {
        // 2026-12-11 修的真实缺陷：早期实现里这两个**不同的键**都得到 "1=a|2=b|2=c"，
        // 核对会把"键集合不一致"当成一致 —— 静默漏报比报错危险得多。
        String first = JdbcReconcileRowSource.keyText(java.util.Arrays.asList("a|2=b", "c"));
        String second = JdbcReconcileRowSource.keyText(java.util.Arrays.asList("a", "b|2=c"));

        assertThat(first).isNotEqualTo(second);
        assertThat(first).contains("\\|");
    }

    @Test
    @DisplayName("组合键文本：NULL 用 \\N 表示，不能与字面量 \"<null>\" 撞车")
    void keyTextDistinguishesNullFromLiteral() {
        String withNull = JdbcReconcileRowSource.keyText(java.util.Arrays.asList((String) null, "x"));
        String withLiteral = JdbcReconcileRowSource.keyText(java.util.Arrays.asList("<null>", "x"));

        assertThat(withNull).isNotEqualTo(withLiteral);
        assertThat(withNull).contains("\\N");
    }

    @Test
    @DisplayName("组合键文本：普通键仍按 1=v1|2=v2 展示（转义只在需要时生效）")
    void keyTextKeepsReadableFormForPlainValues() {
        assertThat(JdbcReconcileRowSource.keyText(java.util.Arrays.asList("42", "abc")))
                .isEqualTo("1=42|2=abc");
    }
}
