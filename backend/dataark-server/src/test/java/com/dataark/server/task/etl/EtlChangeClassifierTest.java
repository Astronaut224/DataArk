package com.dataark.server.task.etl;

import static org.assertj.core.api.Assertions.assertThat;

import com.dataark.server.task.spec.ColumnMapping;
import com.dataark.server.task.spec.ComputedColumnSpec;
import com.dataark.server.task.spec.EtlTableConfig;
import com.dataark.server.task.spec.FilterSpec;
import com.dataark.server.task.spec.TableRouteSpec;
import com.dataark.server.task.spec.TaskSpecDocument;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * ETL 规则变更分类（GL7 §6.3.4）。
 *
 * <p>为什么要钉死：分类错了的后果是**用户看不见的风险**——
 * 把"收紧过滤"当成普通变更，用户会以为只是改了算法，实际是整批删除目标行；
 * 把 sequence 变更当普通变更，保存点恢复后并发保护会静默失效。
 */
class EtlChangeClassifierTest {

    private static final com.fasterxml.jackson.databind.ObjectMapper MAPPER =
            new com.fasterxml.jackson.databind.ObjectMapper();

    /** 构造 AST 节点：分类器只比较节点文本，内容语义无所谓。 */
    private static com.fasterxml.jackson.databind.JsonNode ast(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static TaskSpecDocument document(String sequenceColumn, EtlTableConfig etl) {
        TableRouteSpec route = new TableRouteSpec("shop.orders", "ods.orders",
                List.of(new ColumnMapping("id", "id"), new ColumnMapping("qty", "qty")), etl);
        return new TaskSpecDocument("src", "sink", List.of("shop.orders"), List.of(route),
                1, "lenient", "20001-20004", sequenceColumn, false, true, true,
                EtlTableConfig.CURRENT_EXPRESSION_AST_VERSION);
    }

    private static EtlTableConfig etl(FilterSpec filter, ComputedColumnSpec... computed) {
        return new EtlTableConfig(List.of(computed), filter,
                EtlTableConfig.CURRENT_EXPRESSION_AST_VERSION);
    }

    private static FilterSpec filter(String json) {
        return new FilterSpec(ast(json));
    }

    @Test
    @DisplayName("新建任务：无历史口径，不产生变更项")
    void newTaskHasNoChanges() {
        EtlChangeClassifier.Diff diff = EtlChangeClassifier.classify(
                null, document(null, etl(null)), null, null);

        assertThat(diff.changes()).isEmpty();
        assertThat(diff.hasHighRisk()).isFalse();
        assertThat(diff.summary()).contains("新建任务");
    }

    @Test
    @DisplayName("无实质变化：不算变更（避免天天提示风险）")
    void identicalConfigIsNoChange() {
        TaskSpecDocument same = document(null, etl(filter("{\"a\":1}")));

        EtlChangeClassifier.Diff diff = EtlChangeClassifier.classify(same, same, null, null);

        assertThat(diff.changes()).isEmpty();
        assertThat(diff.hasHighRisk()).isFalse();
    }

    @Test
    @DisplayName("新增行过滤 = 高风险：会把不满足条件的既有目标行删掉")
    void enablingFilterIsHighRisk() {
        EtlChangeClassifier.Diff diff = EtlChangeClassifier.classify(
                document(null, etl(null)),
                document(null, etl(filter("{\"q\":\">0\"}"))), null, null);

        assertThat(diff.hasHighRisk()).isTrue();
        assertThat(diff.structural()).isTrue();
        assertThat(diff.changes()).anySatisfy(change -> {
            assertThat(change.kind()).isEqualTo(EtlChangeClassifier.FILTER_ENABLED);
            assertThat(change.severity()).isEqualTo(EtlChangeClassifier.Severity.HIGH);
            assertThat(change.detail()).contains("会被删除");
        });
    }

    @Test
    @DisplayName("过滤条件变化 = 高风险，且两个方向的风险都要说")
    void changingFilterIsHighRiskBothWays() {
        EtlChangeClassifier.Diff diff = EtlChangeClassifier.classify(
                document(null, etl(filter("{\"q\":\">0\"}"))),
                document(null, etl(filter("{\"q\":\">100\"}"))), null, null);

        assertThat(diff.hasHighRisk()).isTrue();
        assertThat(diff.changes()).anySatisfy(change -> {
            assertThat(change.kind()).isEqualTo(EtlChangeClassifier.FILTER_CHANGED);
            // 只报"变了"不够：用户要知道"收紧会删、放宽会补回"
            assertThat(change.detail()).contains("收紧").contains("放宽");
        });
    }

    @Test
    @DisplayName("取消行过滤 = 高风险（历史被过滤掉的行不会自动回来）")
    void disablingFilterIsHighRisk() {
        EtlChangeClassifier.Diff diff = EtlChangeClassifier.classify(
                document(null, etl(filter("{\"q\":\">0\"}"))),
                document(null, etl(null)), null, null);

        assertThat(diff.hasHighRisk()).isTrue();
        assertThat(diff.changes()).anySatisfy(change ->
                assertThat(change.kind()).isEqualTo(EtlChangeClassifier.FILTER_DISABLED));
    }

    @Test
    @DisplayName("sequence 列变更 = 高风险 + 结构变更（保存点不能直接恢复）")
    void sequenceChangeIsHighRiskAndStructural() {
        EtlChangeClassifier.Diff diff = EtlChangeClassifier.classify(
                document(null, etl(null)), document("ver", etl(null)), null, "ver");

        assertThat(diff.hasHighRisk()).isTrue();
        assertThat(diff.structural()).isTrue();
        assertThat(diff.changes()).anySatisfy(change -> {
            assertThat(change.kind()).isEqualTo("SEQUENCE_CHANGED");
            assertThat(change.detail()).contains("保存点不能直接恢复");
        });
    }

    @Test
    @DisplayName("计算列变化 = 普通变更（口径变了但不改变哪些行存在）")
    void computedColumnChangeIsNormal() {
        ComputedColumnSpec added = new ComputedColumnSpec("c_amount", ast("{\"type\":\"call\"}"));

        EtlChangeClassifier.Diff diff = EtlChangeClassifier.classify(
                document(null, etl(null)), document(null, etl(null, added)), null, null);

        assertThat(diff.hasHighRisk()).isFalse();
        assertThat(diff.changes()).anySatisfy(change -> {
            assertThat(change.kind()).isEqualTo(EtlChangeClassifier.COMPUTED_ADDED);
            assertThat(change.severity()).isEqualTo(EtlChangeClassifier.Severity.NORMAL);
            // 必须说清"存量不回填"，否则用户会以为加了列历史数据就有了
            assertThat(change.detail()).contains("不会自动回填");
        });
    }

    @Test
    @DisplayName("SQL 仅格式差异（大小写/空白/尾分号）且派生 AST 等价：不误报实质变更")
    void sqlFormatOnlyIsNoSemanticChange() {
        EtlTableConfig before = new EtlTableConfig(List.of(), null,
                EtlTableConfig.CURRENT_EXPRESSION_AST_VERSION, EtlTableConfig.MODE_SQL,
                "SELECT id, qty FROM shop.orders");
        EtlTableConfig after = new EtlTableConfig(List.of(), null,
                EtlTableConfig.CURRENT_EXPRESSION_AST_VERSION, EtlTableConfig.MODE_SQL,
                "select id, qty from shop.orders;");

        EtlChangeClassifier.Diff diff = EtlChangeClassifier.classify(
                document(null, before), document(null, after), null, null);

        assertThat(diff.changes()).isEmpty();
        assertThat(diff.hasHighRisk()).isFalse();
    }

    @Test
    @DisplayName("SQL 模式过滤条件变化仍为高风险，不能因换了输入方式绕过确认")
    void sqlFilterChangeIsStillHighRisk() {
        EtlTableConfig before = new EtlTableConfig(List.of(), filter("{\"q\":\">0\"}"),
                EtlTableConfig.CURRENT_EXPRESSION_AST_VERSION, EtlTableConfig.MODE_SQL,
                "SELECT id, qty FROM shop.orders WHERE qty > 0");
        EtlTableConfig after = new EtlTableConfig(List.of(), filter("{\"q\":\">100\"}"),
                EtlTableConfig.CURRENT_EXPRESSION_AST_VERSION, EtlTableConfig.MODE_SQL,
                "SELECT id, qty FROM shop.orders WHERE qty > 100");

        EtlChangeClassifier.Diff diff = EtlChangeClassifier.classify(
                document(null, before), document(null, after), null, null);

        assertThat(diff.hasHighRisk()).isTrue();
        assertThat(diff.changes()).anyMatch(change ->
                EtlChangeClassifier.FILTER_CHANGED.equals(change.kind()));
    }

    @Test
    @DisplayName("列映射只改来源列也会被识别为映射变化（不是只看目标列名）")
    void mappingSourceChangeIsDetected() {
        TaskSpecDocument before = document(null, etl(null));
        TableRouteSpec oldRoute = before.routes().get(0);
        TableRouteSpec newRoute = new TableRouteSpec(oldRoute.sourceTable(), oldRoute.sinkTable(),
                List.of(new ColumnMapping("id", "id"), new ColumnMapping("amount", "qty")),
                oldRoute.etl());
        TaskSpecDocument after = new TaskSpecDocument(before.sourceDatasourceId(),
                before.sinkDatasourceId(), before.sourceTables(), List.of(newRoute),
                before.parallelism(), before.schemaChangeBehavior(), before.serverId(),
                before.sequenceColumn(), before.partialColumnUpdate(),
                before.sharedTableWriteAcknowledged(), before.etlEnabled(),
                before.etlRulesVersion(), before.executionMode());

        EtlChangeClassifier.Diff diff = EtlChangeClassifier.classify(before, after, null, null);

        assertThat(diff.changes()).anySatisfy(change -> {
            assertThat(change.kind()).isEqualTo(EtlChangeClassifier.COLUMNS_CHANGED);
            assertThat(change.detail()).contains("qty→qty").contains("amount→qty");
        });
    }
}
