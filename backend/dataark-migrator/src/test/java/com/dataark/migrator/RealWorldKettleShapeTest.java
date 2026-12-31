package com.dataark.migrator;

import static org.assertj.core.api.Assertions.assertThat;

import com.dataark.migrator.MigrationReport.ColumnMappingDraft;
import com.dataark.migrator.MigrationReport.TableMappingDraft;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 「真实 Kettle 文件形状」回归测试（2026-11-30）。
 *
 * <p><b>这组用例的由来</b>：现场上传 62 个真实文件全部解析成"需要人工确认"，
 * 根因是解析器只认 {@code <steps><step>}，而 Kettle 实际导出的 {@code <step>} 是
 * {@code <transformation>} 的直接子元素 → 步骤数恒为 0。
 * 当时的单元测试用的是自己臆想的 XML（包了 {@code <steps>}），所以**测试全绿而功能全废**。
 *
 * <p>因此这里刻意复刻现场三种真实形状（已脱敏：主机名/IP/口令全部替换）：
 * <ol>
 *   <li>{@code <step>} 直接挂在根下；</li>
 *   <li>同一个转换里既有「取增量水位」的 TableInput，又有业务数据 TableInput；</li>
 *   <li>写入步骤是 Doris Stream Loader 插件，映射用 {@code <mapping><stream_name/><field_name/>}。</li>
 * </ol>
 */
class RealWorldKettleShapeTest {

    private static MigrationReport analyze(String xml, String fileName) {
        return MigrationAnalyzer.analyze(fileName,
                KettleParser.parse(xml.getBytes(StandardCharsets.UTF_8), fileName));
    }

    @Test
    @DisplayName("步骤直接挂在 <transformation> 下（真实 KTR 形状）：能解析出步骤与表映射")
    void parsesStepsWithoutStepsWrapper() {
        String ktr = """
                <?xml version="1.0" encoding="UTF-8"?>
                <transformation>
                  <info><name>case_info</name></info>
                  <connection>
                    <name>src</name><server>db.example</server><type>MYSQL</type>
                    <database>demo</database><port>3306</port><username>reader</username>
                  </connection>
                  <order>
                    <hop><from>表输入</from><to>表输出</to><enabled>Y</enabled></hop>
                  </order>
                  <step>
                    <name>表输入</name><type>TableInput</type><connection>src</connection>
                    <sql>SELECT `id`, `user_name` FROM `orders`;</sql>
                  </step>
                  <step>
                    <name>表输出</name><type>TableOutput</type><connection>sink</connection>
                    <table>orders</table><specify_fields>N</specify_fields>
                  </step>
                </transformation>
                """;

        MigrationReport report = analyze(ktr, "case_info.ktr");

        assertThat(report.stepCount()).as("真实 KTR 没有 <steps> 容器，也要能解析").isEqualTo(2);
        assertThat(report.tables()).hasSize(1);
        TableMappingDraft table = report.tables().get(0);
        assertThat(table.sourceTable()).isEqualTo("orders");
        assertThat(table.sinkTable()).isEqualTo("orders");
        // 尾分号不能影响 SQL 识别；specify_fields=N 时列从 SELECT 列表推导
        assertThat(table.columns()).extracting(ColumnMappingDraft::sinkColumn)
                .containsExactly("id", "user_name");
        assertThat(table.needsManualFix()).isFalse();
        assertThat(report.fullyAutomated()).isTrue();
    }

    @Test
    @DisplayName("水位查询（MAX/常量）不阻塞链路：不会被当成「多读汇入」")
    void ignoresWatermarkInputs() {
        String ktr = """
                <?xml version="1.0"?>
                <transformation>
                  <name>inc</name>
                  <order>
                    <hop><from>last_ts</from><to>表输入</to></hop>
                    <hop><from>表输入</from><to>表输出</to></hop>
                  </order>
                  <step>
                    <name>last_ts</name><type>TableInput</type>
                    <sql>SELECT IFNULL(MAX(`update_time`), '2026-01-01 00:00:00') AS last_ts FROM `orders`;</sql>
                  </step>
                  <step>
                    <name>表输入</name><type>TableInput</type>
                    <sql>SELECT `id`, `amount` FROM `orders`;</sql>
                  </step>
                  <step><name>表输出</name><type>TableOutput</type><table>orders</table></step>
                </transformation>
                """;

        MigrationReport report = analyze(ktr, "inc.ktr");

        assertThat(report.tables()).as("水位查询不能让整条链路被判成 JOIN").hasSize(1);
        assertThat(report.tables().get(0).columns()).extracting(ColumnMappingDraft::sinkColumn)
                .containsExactly("id", "amount");
        assertThat(report.warnings()).anySatisfy(w -> assertThat(w).contains("参数查询"));
    }

    @Test
    @DisplayName("水位步骤排在业务输入之前：草稿源连接仍取业务输入的源库，而不是水位所在的目标库")
    void watermarkBeforeBusinessInputStillUsesSourceConnection() {
        String ktr = """
                <?xml version="1.0"?>
                <transformation>
                  <name>watermark_first</name>
                  <connection>
                    <name>src</name><server>db.example</server><type>MYSQL</type>
                    <database>sjtt_case</database><port>3306</port>
                  </connection>
                  <connection>
                    <name>sink</name><server>doris.example</server><type>MYSQL</type>
                    <database>sichuan</database><port>9030</port>
                  </connection>
                  <order>
                    <hop><from>last_ts</from><to>表输入</to></hop>
                    <hop><from>表输入</from><to>表输出</to></hop>
                  </order>
                  <step>
                    <name>last_ts</name><type>TableInput</type><connection>sink</connection>
                    <sql>SELECT IFNULL(MAX(`update_time`), '2026-01-01 00:00:00') AS last_ts FROM `case_visit_info`;</sql>
                  </step>
                  <step>
                    <name>表输入</name><type>TableInput</type><connection>src</connection>
                    <sql>SELECT `RowGuid`, `update_time` FROM `case_visit_info` WHERE `update_time` >= ?;</sql>
                  </step>
                  <step>
                    <name>表输出</name><type>TableOutput</type><connection>sink</connection>
                    <table>case_visit_info</table>
                  </step>
                </transformation>
                """;

        MigrationReport report = analyze(ktr, "case_visit_info.ktr");

        assertThat(report.tables()).hasSize(1);
        assertThat(report.draft().sourceHostHint())
                .as("水位步骤的 sink 连接不能盖过业务输入的 src 连接").isEqualTo("db.example");
        assertThat(report.draft().sourceDatabaseHint()).isEqualTo("sjtt_case");
        assertThat(report.draft().notes()).anySatisfy(n -> assertThat(n).contains("db.example:3306/sjtt_case"));
    }

    @Test
    @DisplayName("常量水位（select '2026-09-01' as start_date）同样不算数据输入")
    void ignoresConstantWatermark() {
        String ktr = """
                <?xml version="1.0"?>
                <transformation>
                  <name>backfill</name>
                  <order>
                    <hop><from>start</from><to>表输入</to></hop>
                    <hop><from>表输入</from><to>表输出</to></hop>
                  </order>
                  <step>
                    <name>start</name><type>TableInput</type>
                    <sql>select '2026-09-01 00:00:00' as start_date</sql>
                  </step>
                  <step>
                    <name>表输入</name><type>TableInput</type>
                    <sql>SELECT `id` FROM `orders`</sql>
                  </step>
                  <step><name>表输出</name><type>TableOutput</type><table>orders</table></step>
                </transformation>
                """;

        MigrationReport report = analyze(ktr, "backfill.ktr");

        assertThat(report.tables()).hasSize(1);
        assertThat(report.tables().get(0).sourceTable()).isEqualTo("orders");
    }

    @Test
    @DisplayName("时间窗口查询（多个表达式 + 有 FROM）也识别为参数型输入")
    void ignoresWindowQuery() {
        String ktr = """
                <?xml version="1.0"?>
                <transformation>
                  <name>inc2</name>
                  <order>
                    <hop><from>read_sync_window</from><to>read_source_rows</to></hop>
                    <hop><from>read_source_rows</from><to>write_to_doris</to></hop>
                  </order>
                  <step>
                    <name>read_sync_window</name><type>TableInput</type>
                    <sql>SELECT COALESCE(DATE_SUB(MAX(update_time), INTERVAL 1 HOUR), NOW()) AS win_start,
                                DATE_ADD(NOW(), INTERVAL 5 MINUTE) AS win_end
                         FROM work_order_info</sql>
                  </step>
                  <step>
                    <name>read_source_rows</name><type>TableInput</type>
                    <sql>SELECT order_no, id FROM work_order_info</sql>
                  </step>
                  <step><name>write_to_doris</name><type>TableOutput</type><table>work_order_info</table></step>
                </transformation>
                """;

        MigrationReport report = analyze(ktr, "inc2.ktr");

        assertThat(report.tables()).hasSize(1);
        assertThat(report.tables().get(0).sourceTable()).isEqualTo("work_order_info");
    }

    @Test
    @DisplayName("Doris Stream Loader 插件：读 <mapping> 作为列映射")
    void readsDorisStreamLoaderMappings() {
        String ktr = """
                <?xml version="1.0"?>
                <transformation>
                  <name>loader</name>
                  <order>
                    <hop><from>表输入</from><to>Doris Stream loader</to></hop>
                  </order>
                  <step>
                    <name>表输入</name><type>TableInput</type>
                    <sql>SELECT id, order_id FROM orders</sql>
                  </step>
                  <step>
                    <name>Doris Stream loader</name><type>DorisStreamLoaderStep</type>
                    <fenodes>fe.example:8040</fenodes>
                    <database>ods</database>
                    <table>orders</table>
                    <mapping><stream_name>id</stream_name><field_name>id</field_name></mapping>
                    <mapping><stream_name>order_id</stream_name><field_name>order_code</field_name></mapping>
                  </step>
                </transformation>
                """;

        MigrationReport report = analyze(ktr, "loader.ktr");

        assertThat(report.tables()).hasSize(1);
        TableMappingDraft table = report.tables().get(0);
        assertThat(table.sinkTable()).isEqualTo("orders");
        assertThat(table.columns()).extracting(ColumnMappingDraft::sourceColumn)
                .containsExactly("id", "order_id");
        assertThat(table.columns()).extracting(ColumnMappingDraft::sinkColumn)
                .containsExactly("id", "order_code");
        assertThat(table.needsManualFix()).isFalse();
        assertThat(report.steps()).allSatisfy(step -> assertThat(step.supported()).isTrue());
    }

    @Test
    @DisplayName("JOIN 且写入步骤声明了关联列：必须从草稿移除（否则运行时会缺字段）")
    void dropsJoinedColumnsFromExplicitMapping() {
        String ktr = """
                <?xml version="1.0"?>
                <transformation>
                  <name>join</name>
                  <order>
                    <hop><from>读</from><to>写</to></hop>
                  </order>
                  <step>
                    <name>读</name><type>TableInput</type>
                    <sql>SELECT m.id, m.order_id, IFNULL(att.name, m.type_name) AS type_name
                         FROM orders m LEFT JOIN dict att ON att.id = m.type_id</sql>
                  </step>
                  <step>
                    <name>写</name><type>DorisStreamLoaderStep</type>
                    <table>orders</table>
                    <mapping><stream_name>id</stream_name><field_name>id</field_name></mapping>
                    <mapping><stream_name>order_id</stream_name><field_name>order_id</field_name></mapping>
                    <mapping><stream_name>type_name</stream_name><field_name>type_name</field_name></mapping>
                  </step>
                </transformation>
                """;

        MigrationReport report = analyze(ktr, "join.ktr");

        TableMappingDraft table = report.tables().get(0);
        assertThat(table.sourceTable()).isEqualTo("orders");
        assertThat(table.columns()).extracting(ColumnMappingDraft::sinkColumn)
                .as("type_name 依赖关联表，单表同步产不出")
                .containsExactly("id", "order_id");
        assertThat(table.needsManualFix()).isTrue();
        assertThat(report.warnings()).anySatisfy(w -> assertThat(w).contains("依赖关联表"));
    }

    @Test
    @DisplayName("<fields><field> 包裹的写法（TableOutput 指定字段）也能读")
    void readsNestedFieldsWrapper() {
        String ktr = """
                <?xml version="1.0"?>
                <transformation>
                  <name>nested</name>
                  <order><hop><from>读</from><to>写</to></hop></order>
                  <step>
                    <name>读</name><type>TableInput</type>
                    <sql>SELECT order_no FROM orders</sql>
                  </step>
                  <step>
                    <name>写</name><type>TableOutput</type><table>orders</table>
                    <specify_fields>Y</specify_fields>
                    <fields>
                      <field><column_name>order_code</column_name><stream_name>order_no</stream_name></field>
                    </fields>
                  </step>
                </transformation>
                """;

        MigrationReport report = analyze(ktr, "nested.ktr");

        assertThat(report.tables().get(0).columns()).extracting(ColumnMappingDraft::sourceColumn)
                .containsExactly("order_no");
        assertThat(report.tables().get(0).columns()).extracting(ColumnMappingDraft::sinkColumn)
                .containsExactly("order_code");
    }

    @Test
    @DisplayName("旧写法 <steps><step> 仍然兼容（不因为修 bug 破坏既有约定）")
    void stillSupportsLegacyStepsWrapper() {
        String ktr = """
                <?xml version="1.0"?>
                <transformation>
                  <name>legacy</name>
                  <steps>
                    <step><name>读</name><type>TableInput</type><sql>SELECT id FROM orders</sql></step>
                    <step><name>写</name><type>TableOutput</type><table>orders</table></step>
                  </steps>
                </transformation>
                """;

        MigrationReport report = analyze(ktr, "legacy.ktr");

        assertThat(report.stepCount()).isEqualTo(2);
    }
}
