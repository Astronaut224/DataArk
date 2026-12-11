package com.dataark.server.backfill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import com.dataark.engine.etl.L4Result;
import com.dataark.engine.etl.L4Validator;
import com.dataark.server.metadata.ColumnInfo;
import com.dataark.server.metadata.MetadataService;
import com.dataark.server.metadata.TableSchema;
import com.dataark.server.task.spec.ColumnMapping;
import com.dataark.server.task.spec.ComputedColumnSpec;
import com.dataark.server.task.spec.EtlTableConfig;
import com.dataark.server.task.spec.FilterSpec;
import com.dataark.server.task.spec.TableRouteSpec;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/**
 * 补数的表达式渲染：**与实时链路同源**（同一个 {@code ExpressionCompiler}），只取 mysqlText。
 *
 * <p>这是 P3 的核心约束之一：不允许为补数另写一套字段转换/过滤逻辑——
 * 两套逻辑一旦漂移，同一行数据在"实时写入"和"补数写入"下会得到不同结果。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class EtlBackfillRendererTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Mock
    private MetadataService metadataService;

    @Mock
    private L4Validator l4Validator;

    private EtlBackfillRenderer renderer;

    private static final String ROUND_DIV = """
            {"type":"call","function":"ROUND","arguments":[
              {"type":"binary","operator":"DIVIDE",
               "left":{"type":"column","name":"amount"},
               "right":{"type":"literal","kind":"number","value":"2"}},
              {"type":"literal","kind":"number","value":"2"}]}""";

    @BeforeEach
    void setUp() {
        renderer = new EtlBackfillRenderer(metadataService, l4Validator);
        when(l4Validator.validateProjection(any(), any())).thenReturn(L4Result.passed());
        when(metadataService.readTable(anyString(), anyString())).thenReturn(new TableSchema(
                "shop", "orders", "BASE TABLE", null, "InnoDB", List.of(
                        new ColumnInfo("id", "bigint", false, null, "PRI", null, 1),
                        new ColumnInfo("qty", "int", false, null, null, null, 2),
                        new ColumnInfo("amount", "decimal(12,4)", false, null, null, null, 3)),
                List.of(), null, null, false));
    }

    private JsonNode json(String text) {
        try {
            return mapper.readTree(text);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private TableRouteSpec route(String computedJson, String filterJson) {
        List<ComputedColumnSpec> computed = List.of(
                new ComputedColumnSpec("c_amount", json(computedJson), null, null));
        FilterSpec filter = filterJson == null ? null : new FilterSpec(json(filterJson), null);
        return new TableRouteSpec("shop.orders", "ods.orders",
                List.of(new ColumnMapping("id", "id"), new ColumnMapping("qty", "qty")),
                new EtlTableConfig(computed, filter, 1));
    }

    @Test
    @DisplayName("计算列渲染成 MySQL 表达式并固化；绑定带上版本与快照指纹")
    void rendersAndBinds() {
        BackfillEtlBinding binding = renderer.render("bf_1", 7, 1, "src",
                route(ROUND_DIV, null), "{\"snapshot\":1}");

        assertThat(binding).isNotNull();
        assertThat(binding.taskVersion()).isEqualTo(7);
        assertThat(binding.rulesVersion()).isEqualTo(1);
        assertThat(binding.snapshotHash()).hasSize(16);
        assertThat(binding.hasFilter()).isFalse();

        List<java.util.Map.Entry<String, String>> projection =
                EtlBackfillRenderer.parseProjection(binding.projectionJson());
        assertThat(projection).hasSize(1);
        assertThat(projection.get(0).getKey()).isEqualTo("c_amount");
        // 与实时侧同一个编译器产出的 MySQL 文本（列名反引号 + 字面量显式 CAST）
        assertThat(projection.get(0).getValue())
                .contains("ROUND").contains("`amount`").contains("CAST(2 AS DECIMAL(12,4))");
    }

    @Test
    @DisplayName("过滤条件渲染成 MySQL 谓词（boolean 且非空才放行）")
    void rendersFilter() {
        String filter = """
                {"type":"binary","operator":"GT",
                 "left":{"type":"column","name":"qty"},
                 "right":{"type":"literal","kind":"number","value":"0"}}""";

        BackfillEtlBinding binding = renderer.render("bf_2", 1, 1, "src", route(ROUND_DIV, filter), "{}");

        assertThat(binding.hasFilter()).isTrue();
        assertThat(binding.filterSql()).contains("`qty`").contains(">");
    }

    @Test
    @DisplayName("无 ETL 的表：返回 null（走原有补数路径，不做任何改造）")
    void noEtlReturnsNull() {
        TableRouteSpec plain = new TableRouteSpec("shop.orders", "ods.orders",
                List.of(new ColumnMapping("id", "id")), null);

        assertThat(renderer.render("bf_3", 1, 1, "src", plain, "{}")).isNull();
    }

    @Test
    @DisplayName("引用了不存在的列：拒绝补数（不能带着坏表达式去读数据）")
    void rejectsUnknownColumn() {
        String bad = """
                {"type":"call","function":"ROUND","arguments":[
                  {"type":"column","name":"not_exists"},
                  {"type":"literal","kind":"number","value":"2"}]}""";

        assertThatThrownBy(() -> renderer.render("bf_4", 1, 1, "src", route(bad, null), "{}"))
                .isInstanceOf(IllegalStateException.class)
                // 文案中性化：同一渲染器同时服务补数（P3）与核对（P4），
                // 断言应盯「哪一列 + 什么原因」，而不是绑死某个用途的措辞
                .hasMessageContaining("not_exists")
                .hasMessageContaining("无法渲染");
    }
}
