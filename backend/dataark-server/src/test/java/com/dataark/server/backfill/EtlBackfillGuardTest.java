package com.dataark.server.backfill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dataark.server.common.api.ApiException;
import com.dataark.server.task.spec.ColumnMapping;
import com.dataark.server.task.spec.ComputedColumnSpec;
import com.dataark.server.task.spec.EtlTableConfig;
import com.dataark.server.task.spec.FilterSpec;
import com.dataark.server.task.spec.TableRouteSpec;
import com.dataark.server.task.spec.TaskSpecDocument;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 补数侧 ETL 护栏（P3 决策二 + 并发安全）。
 *
 * <p>这些断言对应评审确认的禁止项：**必须在服务端拦截**，不能靠界面隐藏或文档约定。
 */
class EtlBackfillGuardTest {

    private static Map<String, Object> filterNode() {
        return Map.of("type", "binary", "operator", "GT",
                "left", Map.of("type", "column", "name", "qty"),
                "right", Map.of("type", "literal", "kind", "number", "value", "0"));
    }

    private static TableRouteSpec route(boolean withFilter) {
        List<ComputedColumnSpec> computed = List.of(new ComputedColumnSpec("c1",
                new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(
                        Map.of("type", "column", "name", "qty")), null, null));
        FilterSpec filter = withFilter
                ? new FilterSpec(new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(filterNode()), null)
                : null;
        return new TableRouteSpec("shop.orders", "ods.orders",
                List.of(new ColumnMapping("id", "id"), new ColumnMapping("qty", "qty")),
                new EtlTableConfig(computed, filter, 1));
    }

    private static TaskSpecDocument document(boolean etlEnabled, boolean partial, TableRouteSpec route) {
        // 12 个组件：(sourceDs, sinkDs, sourceTables, routes, parallelism, schemaChange,
        //            serverId, sequenceColumn, partialColumnUpdate, sharedAck, etlEnabled, rulesVersion)
        return new TaskSpecDocument("src", "sink", List.of("shop.orders"), List.of(route), 1,
                "lenient", "5400-5404", null, partial, false, etlEnabled, 1);
    }

    @Test
    @DisplayName("非 ETL 旧任务：一条都不拦（保留原有部分列补数能力）")
    void legacyTaskUntouched() {
        TableRouteSpec plain = new TableRouteSpec("shop.orders", "ods.orders",
                List.of(new ColumnMapping("id", "id")), null);
        assertThatCode(() -> EtlBackfillGuard.checkCreate(
                document(false, false, plain), plain, List.of("id"), true, List.of()))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("ETL 任务临时选择部分输出字段：拒绝，并说明原因")
    void rejectsPartialOutputForEtl() {
        TableRouteSpec route = route(false);
        assertThatThrownBy(() -> EtlBackfillGuard.checkCreate(
                document(true, false, route), route, List.of("id"), false, List.of()))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("不支持补数时临时选择输出字段")
                .hasMessageContaining("未选的列会保留旧值");
    }

    @Test
    @DisplayName("ETL 任务按完整字段映射补数：允许")
    void allowsFullMappingForEtl() {
        TableRouteSpec route = route(false);
        assertThatCode(() -> EtlBackfillGuard.checkCreate(
                document(true, false, route), route, List.of("id", "qty"), false, List.of()))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("ETL + partial_columns：拒绝（两者叠加无法确定列归属）")
    void rejectsPartialColumnUpdateCombo() {
        TableRouteSpec route = route(false);
        assertThatThrownBy(() -> EtlBackfillGuard.checkCreate(
                document(true, true, route), route, List.of("id", "qty"), false, List.of()))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("partial_columns");
    }

    @Test
    @DisplayName("ETL + 共享目标表：拒绝，并给出出路")
    void rejectsSharedTable() {
        TableRouteSpec route = route(false);
        assertThatThrownBy(() -> EtlBackfillGuard.checkCreate(
                document(true, false, route), route, List.of("id", "qty"), false,
                List.of("目标表 ods.orders 同时被任务「另一个」写入")))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("共享写入")
                .hasMessageContaining("独占目标表");
    }

    @Test
    @DisplayName("行过滤 + 实时正在跑：拒绝并发，并指向受控编排")
    void rejectsFilterWithRealtimeRunning() {
        TableRouteSpec route = route(true);
        assertThatThrownBy(() -> EtlBackfillGuard.checkCreate(
                document(true, false, route), route, List.of("id", "qty"), true, List.of()))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("行过滤")
                .hasMessageContaining("受控编排");
    }

    @Test
    @DisplayName("行过滤 + 实时未运行（走编排停完再补）：允许")
    void allowsFilterWhenRealtimeStopped() {
        TableRouteSpec route = route(true);
        assertThatCode(() -> EtlBackfillGuard.checkCreate(
                document(true, false, route), route, List.of("id", "qty"), false, List.of()))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("判定只看是否有 ETL：无 ETL 的映射表不受影响")
    void plainRouteInsideEtlTaskIsNotBlocked() {
        TableRouteSpec plain = new TableRouteSpec("shop.other", "ods.other",
                List.of(new ColumnMapping("id", "id")), null);
        assertThatCode(() -> EtlBackfillGuard.checkCreate(
                document(true, true, plain), plain, List.of("id"), true, List.of("冲突")))
                .doesNotThrowAnyException();
        assertThat(plain.hasEtl()).isFalse();
    }
}
