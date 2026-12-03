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
}
