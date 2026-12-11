package com.dataark.engine.pipeline;

import static org.assertj.core.api.Assertions.assertThat;

import com.dataark.engine.spec.ColumnProjection;
import com.dataark.engine.spec.ComputedColumn;
import com.dataark.engine.spec.DorisSink;
import com.dataark.engine.spec.MySqlSource;
import com.dataark.engine.spec.TableRoute;
import com.dataark.engine.spec.TableTransform;
import com.dataark.engine.spec.TaskSpec;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 计算列与行过滤的 YAML 渲染。
 *
 * <p>两条硬要求：
 * <ol>
 *   <li>只输出 CDC 3.7 原生属性（{@code projection} / {@code filter}），不出现自定义键；</li>
 *   <li>**没有 ETL 时输出与 P2 之前逐字节相同**——这是向下兼容的底线。</li>
 * </ol>
 */
class EtlTransformYamlTest {

    private static TaskSpec spec(List<TableTransform> transforms) {
        MySqlSource source = new MySqlSource("mysql.local", 3306, "shop", "reader", "pw",
                List.of("shop.orders"), "5400-5404", "UTC", Map.of(), null);
        DorisSink sink = new DorisSink(List.of("doris.local:8030"), "root", "pw", "ods", 1, true, null,
                Map.of());
        return new TaskSpec("p2-etl", 1, "lenient", source, sink,
                List.of(new TableRoute("shop.orders", "ods.orders")), transforms);
    }

    @Test
    @DisplayName("无 ETL：只有列改名，输出与改造前一致（无 filter 行）")
    void noEtlKeepsOriginalShape() {
        TableTransform transform = new TableTransform("shop.orders",
                List.of(new ColumnProjection("order_no", "order_code"), new ColumnProjection("id", "id")));

        String yaml = FlinkCdcYamlGenerator.generate(spec(List.of(transform)));

        assertThat(yaml).contains("""
                transform:
                  - source-table: "shop.orders"
                    projection: "order_no AS order_code, id"
                """);
        assertThat(yaml).doesNotContain("filter:");
        assertThat(yaml).doesNotContain("computed");
    }

    @Test
    @DisplayName("计算列：追加在映射列之后，形如 表达式 AS 目标列")
    void computedColumnsAppended() {
        TableTransform transform = new TableTransform("shop.orders",
                List.of(new ColumnProjection("id", "id")),
                List.of(new ComputedColumn("amount_yuan", "ROUND((amount / rate), 2)", "ROUND((`amount` / `rate`), 2)")),
                null);

        String yaml = FlinkCdcYamlGenerator.generate(spec(List.of(transform)));

        assertThat(yaml).contains("projection: \"id, ROUND((amount / rate), 2) AS amount_yuan\"");
    }

    @Test
    @DisplayName("行过滤：单独一行 filter，键名是 CDC 原生属性")
    void filterEmittedAsNativeAttribute() {
        TableTransform transform = new TableTransform("shop.orders",
                List.of(new ColumnProjection("id", "id")),
                List.of(),
                "(qty > 0)");

        String yaml = FlinkCdcYamlGenerator.generate(spec(List.of(transform)));

        assertThat(yaml).contains("""
                  - source-table: "shop.orders"
                    projection: "id"
                    filter: "(qty > 0)"
                """);
    }

    @Test
    @DisplayName("只做过滤（不改列）：省略 projection，只输出 filter")
    void filterOnly() {
        TableTransform transform = new TableTransform("shop.orders", List.of(), List.of(), "(qty > 0)");

        String yaml = FlinkCdcYamlGenerator.generate(spec(List.of(transform)));

        assertThat(yaml).contains("    filter: \"(qty > 0)\"");
        assertThat(yaml).doesNotContain("projection:");
    }

    @Test
    @DisplayName("空 transform 在校验阶段就被拒绝（装配器不应产出无意义的 transform）")
    void emptyTransformRejectedByValidator() {
        TableTransform transform = new TableTransform("shop.orders", List.of());
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> FlinkCdcYamlGenerator.generate(spec(List.of(transform))))
                .isInstanceOf(com.dataark.engine.spec.TaskSpecException.class)
                .hasMessageContaining("列映射不能为空");
    }

    @Test
    @DisplayName("TransformRenderer.isEmpty：空 transform 不产生任何输出（供装配器判断）")
    void isEmptyHelper() {
        assertThat(TransformRenderer.isEmpty(new TableTransform("shop.orders", List.of()))).isTrue();
        assertThat(TransformRenderer.isEmpty(new TableTransform("shop.orders",
                List.of(new ColumnProjection("id", "id"))))).isFalse();
    }

    @Test
    @DisplayName("只输出 CDC 原生键：不出现自定义 YAML 属性")
    void noCustomKeys() {
        TableTransform transform = new TableTransform("shop.orders",
                List.of(new ColumnProjection("id", "id")),
                List.of(new ComputedColumn("c1", "UPPER(s1)", "UPPER(`s1`)")),
                "(qty > 0)");
        String yaml = FlinkCdcYamlGenerator.generate(spec(List.of(transform)));

        String transformBlock = yaml.substring(yaml.indexOf("transform:"));
        assertThat(transformBlock).doesNotContain("etl", "computed", "expression", "mysql");
        // transform 块里只允许 source-table / projection / filter 三个键
        assertThat(transformBlock.lines()
                .filter(line -> line.startsWith("    "))
                .map(line -> line.trim().split(":")[0])
                .distinct()
                .toList()).allMatch(key -> List.of("projection", "filter").contains(key));
    }

    @Test
    @DisplayName("多表各自独立：A 表计算列不影响 B 表")
    void multipleTablesIndependent() {
        MySqlSource source = new MySqlSource("mysql.local", 3306, "shop", "reader", "pw",
                List.of("shop.a", "shop.b"), "5400-5404", "UTC", Map.of(), null);
        DorisSink sink = new DorisSink(List.of("doris.local:8030"), "root", "pw", "ods", 1, true, null,
                Map.of());
        TaskSpec spec = new TaskSpec("p2-multi", 1, "lenient", source, sink,
                List.of(new TableRoute("shop.a", "ods.a"), new TableRoute("shop.b", "ods.b")),
                List.of(
                        new TableTransform("shop.a", List.of(new ColumnProjection("id", "id")),
                                List.of(new ComputedColumn("c1", "UPPER(s1)", "UPPER(`s1`)")), "(qty > 0)"),
                        new TableTransform("shop.b", List.of(new ColumnProjection("id", "id")))));

        String yaml = FlinkCdcYamlGenerator.generate(spec);
        // 注意要先定位到 transform 块：source.tables 里也有 "shop.a,shop.b"，
        // 直接用 indexOf("shop.a") 会切到 route/tables 上
        String block = yaml.substring(yaml.indexOf("transform:"));
        String a = block.substring(block.indexOf("shop.a"), block.indexOf("shop.b"));
        assertThat(a).contains("UPPER(s1) AS c1", "filter: \"(qty > 0)\"");

        // B 表不该沾上 A 的计算列或 filter
        String b = block.substring(block.indexOf("shop.b"));
        assertThat(b).doesNotContain("c1", "filter:");
    }
    @Test
    @DisplayName("组合：字段改名 + 计算列 + 行过滤 同时存在，三者互不覆盖")
    void renameComputedFilterTogether() {
        TableTransform transform = new TableTransform("shop.orders",
                List.of(new ColumnProjection("order_no", "order_code"), new ColumnProjection("id", "id")),
                List.of(new ComputedColumn("c1", "UPPER(s1)", "UPPER(`s1`)")),
                "(qty > 0)");

        String yaml = FlinkCdcYamlGenerator.generate(spec(List.of(transform)));

        assertThat(yaml).contains("projection: \"order_no AS order_code, id, UPPER(s1) AS c1\"");
        assertThat(yaml).contains("filter: \"(qty > 0)\"");
    }

    @Test
    @DisplayName("组合：只同步部分列 + 行过滤（投影列集合与过滤条件互不影响）")
    void subsetProjectionWithFilter() {
        TableTransform transform = new TableTransform("shop.orders",
                List.of(new ColumnProjection("id", "id"), new ColumnProjection("qty", "qty")),
                List.of(),
                "(qty > 0)");

        String yaml = FlinkCdcYamlGenerator.generate(spec(List.of(transform)));

        // 只投影两列，且过滤仍然输出
        assertThat(yaml).contains("projection: \"id, qty\"");
        assertThat(yaml).contains("filter: \"(qty > 0)\"");
        // 不应因为过滤而把未投影的列塞进 projection
        assertThat(yaml).doesNotContain("amount");
    }

    @Test
    @DisplayName("组合：部分列更新（partial_columns）与行过滤共存，sink 属性不受影响")
    void partialColumnsWithFilter() {
        MySqlSource source = new MySqlSource("mysql.local", 3306, "shop", "reader", "pw",
                List.of("shop.orders"), "5400-5404", "UTC", Map.of(), null);
        DorisSink sink = new DorisSink(List.of("doris.local:8030"), "root", "pw", "ods", 1, true, null,
                Map.of("sink.properties.partial_columns", "true",
                        "sink.properties.columns", "id,qty,c1"));
        TaskSpec spec = new TaskSpec("p2-partial", 1, "lenient", source, sink,
                List.of(new TableRoute("shop.orders", "ods.orders")),
                List.of(new TableTransform("shop.orders",
                        List.of(new ColumnProjection("id", "id"), new ColumnProjection("qty", "qty")),
                        List.of(new ComputedColumn("c1", "UPPER(s1)", "UPPER(`s1`)")),
                        "(qty > 0)")));

        String yaml = FlinkCdcYamlGenerator.generate(spec);

        assertThat(yaml).contains("sink.properties.partial_columns");
        assertThat(yaml).contains("filter: \"(qty > 0)\"");
        assertThat(yaml).contains("UPPER(s1) AS c1");
    }
}
