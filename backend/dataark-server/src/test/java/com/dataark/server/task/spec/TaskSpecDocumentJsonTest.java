package com.dataark.server.task.spec;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 任务快照（{@code sync_task_version.spec_json}）的往返契约。
 *
 * <p>为什么必须钉住：2026-12-11 真机验收发现——ETL 任务保存后，**提交出来的 pipeline YAML 里没有
 * {@code transform}**，目标端计算列全为 NULL，而同一版本的「YAML 预览」却有 transform。
 * 两者唯一差别是：预览用内存里的 {@link TaskSpecDocument}，提交用的是从 {@code spec_json}
 * **反序列化**回来的文档。若反序列化把 {@code etlEnabled} 丢了，装配期就会走「ETL 关闭」分支，
 * **静默**生成不带 transform 的 YAML——作业跑得通、数据却在丢列，这是最危险的一类缺陷。
 *
 * <p>所以这里断言的不只是"能读回来"，而是**每一个 ETL 字段都还在**。
 */
class TaskSpecDocumentJsonTest {

    /**
     * 与 Spring Boot 的 ObjectMapper 行为对齐：
     * <ul>
     *   <li>{@code FAIL_ON_UNKNOWN_PROPERTIES=false}——Spring Boot 默认关闭，否则快照里多出的
     *       只读派生属性（例如 {@code EtlTableConfig.is_empty()} 序列化出的 {@code empty}）
     *       会让反序列化直接抛异常；</li>
     *   <li>{@code default-property-inclusion=non_null}——与 application.yml 一致。</li>
     * </ul>
     * 用裸 {@code new ObjectMapper()} 测会偏离生产，反而把真实缺陷藏起来。
     */
    private final ObjectMapper mapper = new ObjectMapper()
            .setSerializationInclusion(JsonInclude.Include.NON_NULL)
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private TaskSpecDocument sample() {
        TableRouteSpec route = new TableRouteSpec(
                "p3_verify.p3_orders",
                "p3_verify.p3_orders",
                List.of(new ColumnMapping("id", "id"), new ColumnMapping("amount", "amount")),
                new EtlTableConfig(
                        List.of(new ComputedColumnSpec("c_amount", mapper.createObjectNode()
                                .put("type", "column").put("name", "amount"), "amount", "备注")),
                        new FilterSpec(mapper.createObjectNode().put("type", "column").put("name", "id"), "id"),
                        EtlTableConfig.CURRENT_EXPRESSION_AST_VERSION));
        return new TaskSpecDocument(
                "ds_src", "ds_sink", List.of("p3_verify.p3_orders"), List.of(route),
                1, "lenient", "23011-23014", null, false, true,
                true, TaskSpecDocument.CURRENT_ETL_RULES_VERSION);
    }

    @Test
    @DisplayName("ETL 任务快照往返：etlEnabled / 规则版本 / 计算列 / 过滤条件 一个都不能丢")
    void etlFieldsSurviveRoundTrip() throws Exception {
        TaskSpecDocument original = sample();
        String json = mapper.writeValueAsString(original);
        TaskSpecDocument restored = mapper.readValue(json, TaskSpecDocument.class);

        assertThat(restored.etlEnabled())
                .as("etlEnabled 丢失会让提交期静默生成不带 transform 的 YAML（真机缺陷形态）")
                .isTrue();
        assertThat(restored.etlRulesVersion()).isEqualTo(TaskSpecDocument.CURRENT_ETL_RULES_VERSION);
        assertThat(restored.routes()).hasSize(1);
        assertThat(restored.routes().get(0).hasEtl()).isTrue();
        assertThat(restored.routes().get(0).etl().computedColumns()).hasSize(1);
        assertThat(restored.routes().get(0).etl().filter()).isNotNull();
        assertThat(restored.partialColumnUpdate()).isFalse();
        assertThat(restored.sharedTableWriteAcknowledged()).isTrue();
    }

    @Test
    @DisplayName("非 ETL 旧快照（没有 etlEnabled 字段）反序列化后视为关闭，保持向下兼容")
    void legacySnapshotWithoutEtlFields() throws Exception {
        String legacy = """
                {"sourceDatasourceId":"ds_src","sinkDatasourceId":"ds_sink",
                 "sourceTables":["demo.orders"],
                 "routes":[{"sourceTable":"demo.orders","sinkTable":"ods.orders","columns":[]}],
                 "parallelism":1,"schemaChangeBehavior":"lenient","serverId":"5400-5404"}
                """;
        TaskSpecDocument restored = mapper.readValue(legacy, TaskSpecDocument.class);
        assertThat(restored.etlEnabled()).isFalse();
        assertThat(restored.etlRulesVersion()).isEqualTo(TaskSpecDocument.CURRENT_ETL_RULES_VERSION);
        assertThat(restored.routes().get(0).hasEtl()).isFalse();
    }
}
