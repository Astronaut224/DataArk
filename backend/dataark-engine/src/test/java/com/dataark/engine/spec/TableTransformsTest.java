package com.dataark.engine.spec;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 冗余 projection 的判定。
 *
 * <p>背景（现场 2026-12-04）：`plan_finish_Time` 这类混合大小写列名会让 Flink CDC 的
 * Calcite 校验失败（`Column 'plan_finish_Time' not found in any table`），而源库不允许改名。
 * 全列直通时投影是冗余的，省略它即可绕过解析——但判定必须严格，否则会悄悄改掉用户的选列。
 */
class TableTransformsTest {

    @Test
    @DisplayName("全列直通且无改名：判定为冗余（可以省略 projection）")
    void identityFullSetIsRedundant() {
        List<ColumnProjection> projections = List.of(
                new ColumnProjection("id", "id"),
                new ColumnProjection("plan_finish_Time", "plan_finish_Time"));

        assertThat(TableTransforms.isIdentityAndComplete(
                projections, List.of("id", "plan_finish_Time"))).isTrue();
    }

    @Test
    @DisplayName("有改名：不冗余（必须保留 AS 语义）")
    void renamedIsNotRedundant() {
        List<ColumnProjection> projections = List.of(
                new ColumnProjection("id", "id"),
                new ColumnProjection("order_no", "order_code"));

        assertThat(TableTransforms.isIdentityAndComplete(
                projections, List.of("id", "order_no"))).isFalse();
    }

    @Test
    @DisplayName("只选部分列：不冗余（省略会同步多余列）")
    void subsetIsNotRedundant() {
        List<ColumnProjection> projections = List.of(new ColumnProjection("id", "id"));

        assertThat(TableTransforms.isIdentityAndComplete(
                projections, List.of("id", "order_no"))).isFalse();
    }

    @Test
    @DisplayName("顺序不同：不冗余（投影顺序决定写入顺序）")
    void reorderedIsNotRedundant() {
        List<ColumnProjection> projections = List.of(
                new ColumnProjection("order_no", "order_no"),
                new ColumnProjection("id", "id"));

        assertThat(TableTransforms.isIdentityAndComplete(
                projections, List.of("id", "order_no"))).isFalse();
    }

    @Test
    @DisplayName("名字大小写不同也算不同（不能当成同名）")
    void caseDifferenceIsNotIdentity() {
        List<ColumnProjection> projections = List.of(
                new ColumnProjection("plan_finish_time", "plan_finish_time"));

        assertThat(TableTransforms.isIdentityAndComplete(
                projections, List.of("plan_finish_Time"))).isFalse();
    }

    @Test
    @DisplayName("源表结构未知（空列表）时保持保守：不判定为冗余")
    void unknownSchemaIsConservative() {
        List<ColumnProjection> projections = List.of(new ColumnProjection("id", "id"));

        assertThat(TableTransforms.isIdentityAndComplete(projections, List.of())).isFalse();
    }
}
