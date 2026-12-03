package com.dataark.migrator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dataark.migrator.MigrationReport.ColumnMappingDraft;
import com.dataark.migrator.MigrationReport.StepReport;
import com.dataark.migrator.MigrationReport.TableMappingDraft;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 解析与迁移分析测试。
 *
 * <p>核心原则：**能转的转，不能转的说清楚**——不允许「猜一个看起来合理的映射」蒙混过关。
 */
class MigrationAnalyzerTest {

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    /** 典型 Kettle 转换：TableInput(MySQL) → TableOutput(Doris)。 */
    private static final String SIMPLE_KTR = """
            <?xml version="1.0" encoding="UTF-8"?>
            <transformation>
              <name>orders_to_doris</name>
              <description>订单同步</description>
              <connection>
                <name>mysql_src</name><type>MYSQL</type>
                <server>10.0.0.5</server><port>3306</port>
                <database>demo</database><username>reader</username>
              </connection>
              <steps>
                <step>
                  <name>读订单</name><type>TableInput</type><connection>mysql_src</connection>
                  <sql>SELECT id, order_no, amount FROM demo.orders</sql>
                </step>
                <step>
                  <name>写 Doris</name><type>TableOutput</type><connection>doris_sink</connection>
                  <table>ods.orders</table>
                  <field><column_name>id</column_name><stream_name>id</stream_name></field>
                  <field><column_name>order_no</column_name><stream_name>order_no</stream_name></field>
                  <field><column_name>amount</column_name><stream_name>amount</stream_name></field>
                </step>
              </steps>
              <order>
                <hop><from>读订单</from><to>写 Doris</to></hop>
              </order>
            </transformation>
            """;

    @Test
    @DisplayName("简单 KTR：解析出连接、步骤、跳线，并生成可用的表/列映射草稿")
    void analyzesSimpleTransformation() {
        MigrationReport report = MigrationAnalyzer.analyze(
                "orders.ktr", KettleParser.parse(bytes(SIMPLE_KTR), "orders.ktr"));

        assertThat(report.kind()).isEqualTo("TRANSFORMATION");
        assertThat(report.kettleName()).isEqualTo("orders_to_doris");
        assertThat(report.stepCount()).isEqualTo(2);
        assertThat(report.steps()).allMatch(StepReport::supported);

        TableMappingDraft table = report.tables().get(0);
        assertThat(table.sourceTable()).isEqualTo("orders");
        assertThat(table.sinkTable()).isEqualTo("ods.orders");
        assertThat(table.columns()).extracting(ColumnMappingDraft::sinkColumn)
                .containsExactly("id", "order_no", "amount");
        assertThat(table.needsManualFix()).isFalse();

        assertThat(report.draft().sourceHostHint()).isEqualTo("10.0.0.5");
        assertThat(report.draft().sourceDatabaseHint()).isEqualTo("demo");
        assertThat(report.fullyAutomated()).isTrue();
    }

    @Test
    @DisplayName("脚本步骤：标记不支持并说明「平台禁止执行上传文件中的脚本代码」")
    void reportsScriptStepAsUnsupported() {
        String ktr = """
                <?xml version="1.0"?>
                <transformation>
                  <name>with_script</name>
                  <steps>
                    <step><name>读</name><type>TableInput</type><sql>SELECT id FROM demo.t</sql></step>
                    <step>
                      <name>脚本</name><type>JavaScript</type>
                      <script>java.lang.Runtime.getRuntime().exec("rm -rf /");</script>
                    </step>
                    <step>
                      <name>写</name><type>TableOutput</type><table>ods.t</table>
                      <field><column_name>id</column_name><stream_name>id</stream_name></field>
                    </step>
                  </steps>
                </transformation>
                """;

        MigrationReport report = MigrationAnalyzer.analyze("s.ktr", KettleParser.parse(bytes(ktr), "s.ktr"));

        StepReport script = report.steps().stream()
                .filter(step -> "JavaScript".equals(step.type())).findFirst().orElseThrow();
        assertThat(script.supported()).isFalse();
        assertThat(script.reason()).contains("禁止执行").contains("脚本");
        assertThat(report.fullyAutomated()).isFalse();
        // 关键：脚本正文没有进入模型（解析器不留可执行内容）
        assertThat(report.toString()).doesNotContain("rm -rf");
    }

    @Test
    @DisplayName("外部命令/HTTP 步骤也不支持（不执行、不代理）")
    void reportsShellAndHttpAsUnsupported() {
        String ktr = """
                <?xml version="1.0"?>
                <transformation>
                  <name>mixed</name>
                  <steps>
                    <step><name>命令</name><type>Shell</type><script>curl attacker</script></step>
                    <step><name>调用</name><type>HTTP</type><url>http://169.254.169.254/latest</url></step>
                    <step><name>读</name><type>TableInput</type><sql>SELECT id FROM demo.t</sql></step>
                    <step><name>写</name><type>TableOutput</type><table>ods.t</table></step>
                  </steps>
                </transformation>
                """;

        MigrationReport report = MigrationAnalyzer.analyze("m.ktr", KettleParser.parse(bytes(ktr), "m.ktr"));

        assertThat(report.steps().stream().filter(step -> !step.supported()).map(StepReport::type))
                .contains("Shell", "HTTP");
        assertThat(report.fullyAutomated()).isFalse();
    }

    @Test
    @DisplayName("JOIN：取主表、丢掉关联列，并明确要求人工确认（2026-11-30 契约变更）")
    void doesNotGuessForComplexSql() {
        String ktr = """
                <?xml version="1.0"?>
                <transformation>
                  <name>join</name>
                  <steps>
                    <step><name>读</name><type>TableInput</type>
                      <sql>SELECT a.id, b.name FROM demo.a a JOIN demo.b b ON a.id = b.id</sql></step>
                    <step><name>写</name><type>TableOutput</type><table>ods.ab</table>
                      <field><column_name>id</column_name><stream_name>id</stream_name></field></step>
                  </steps>
                </transformation>
                """;

        MigrationReport report = MigrationAnalyzer.analyze("j.ktr", KettleParser.parse(bytes(ktr), "j.ktr"));

        assertThat(report.warnings()).anySatisfy(warning ->
                assertThat(warning).contains("JOIN").contains("无法迁移"));
        TableMappingDraft table = report.tables().get(0);
        // 主表取 FROM 的第一张表（a），不猜"关联后的结果"
        assertThat(table.sourceTable()).isEqualTo("a");
        // 来自关联表 b 的 name 不能出现在草稿列里：单表同步产不出它
        assertThat(table.columns()).extracting(ColumnMappingDraft::sinkColumn).containsExactly("id");
        // 丢列会改变数据内容，必须人工确认
        assertThat(table.needsManualFix()).isTrue();
        assertThat(report.fullyAutomated()).isFalse();
    }

    @Test
    @DisplayName("通配符列（SELECT *）：列需人工补全")
    void warnsOnWildcardColumns() {
        String ktr = """
                <?xml version="1.0"?>
                <transformation>
                  <name>star</name>
                  <steps>
                    <step><name>读</name><type>TableInput</type><sql>SELECT * FROM demo.orders</sql></step>
                    <step><name>写</name><type>TableOutput</type><table>ods.orders</table></step>
                  </steps>
                </transformation>
                """;

        MigrationReport report = MigrationAnalyzer.analyze("s.ktr", KettleParser.parse(bytes(ktr), "s.ktr"));

        assertThat(report.warnings()).anySatisfy(warning -> assertThat(warning).contains("通配符"));
        assertThat(report.warnings()).anySatisfy(warning ->
                assertThat(warning).contains("未声明字段映射"));
    }

    @Test
    @DisplayName("KJB 作业：不迁移编排，提示对内部转换单独上传")
    void handlesJobFile() {
        String kjb = """
                <?xml version="1.0"?>
                <job>
                  <name>nightly</name>
                  <entries>
                    <entry><name>转换1</name><type>TRANS</type><filename>a.ktr</filename></entry>
                    <entry><name>清理</name><type>SHELL</type></entry>
                  </entries>
                </job>
                """;

        MigrationReport report = MigrationAnalyzer.analyze("n.kjb", KettleParser.parse(bytes(kjb), "n.kjb"));

        assertThat(report.kind()).isEqualTo("JOB");
        assertThat(report.stepCount()).isEqualTo(2);
        assertThat(report.warnings()).anySatisfy(warning ->
                assertThat(warning).contains("作业").contains(".ktr"));
        assertThat(report.tables()).isEmpty();
    }

    @Test
    @DisplayName("根元素不是 Kettle：给出可读错误而不是空报告")
    void rejectsNonKettleXml() {
        assertThatThrownBy(() -> KettleParser.parse(bytes("<project><name>x</name></project>"), "p.xml"))
                .isInstanceOf(KettleException.class)
                .hasMessageContaining("不是 Kettle 文件");
    }

    @Test
    @DisplayName("一读多写：按目标表拆成多条映射（B25；旧行为只留第一个）")
    void splitsFanOut() {
        String ktr = """
                <?xml version="1.0"?>
                <transformation>
                  <name>multi</name>
                  <steps>
                    <step><name>读</name><type>TableInput</type><sql>SELECT id FROM demo.t</sql></step>
                    <step><name>写1</name><type>TableOutput</type><table>ods.a</table>
                      <field><column_name>id</column_name><stream_name>id</stream_name></field></step>
                    <step><name>写2</name><type>TableOutput</type><table>ods.b</table>
                      <field><column_name>id</column_name><stream_name>id</stream_name></field></step>
                  </steps>
                </transformation>
                """;

        MigrationReport report = MigrationAnalyzer.analyze("mu.ktr", KettleParser.parse(bytes(ktr), "mu.ktr"));

        // 同一源表写两个目标表：这是两条独立的迁移，能安全拆开，不该丢一条
        assertThat(report.tables()).hasSize(2);
        assertThat(report.tables()).extracting(TableMappingDraft::sinkTable)
                .containsExactlyInAnyOrder("ods.a", "ods.b");
        assertThat(report.tables()).allSatisfy(table ->
                assertThat(table.sourceTable()).isEqualTo("t"));
        assertThat(report.warnings()).anySatisfy(warning ->
                assertThat(warning).contains("一读多写").contains("2 条表映射"));
        // 草稿里也要提示"一个任务一张表"
        assertThat(report.draft().tables()).hasSize(2);
        assertThat(report.draft().notes()).anySatisfy(note ->
                assertThat(note).contains("分别建任务"));
    }

    // ------------------------------------------------------------------ B25 多表拆分

    @Test
    @DisplayName("B25：两条独立链路按跳线拆成两条映射（互不相干）")
    void splitsIndependentChainsByHops() {
        String ktr = """
                <?xml version="1.0"?>
                <transformation>
                  <name>two-chains</name>
                  <steps>
                    <step><name>读A</name><type>TableInput</type><connection>src</connection>
                      <sql>SELECT id, name FROM demo.a</sql></step>
                    <step><name>写A</name><type>TableOutput</type><connection>sink</connection>
                      <table>ods.a</table>
                      <field><column_name>id</column_name><stream_name>id</stream_name></field></step>
                    <step><name>读B</name><type>TableInput</type><connection>src</connection>
                      <sql>SELECT id, name FROM demo.b</sql></step>
                    <step><name>写B</name><type>TableOutput</type><connection>sink</connection>
                      <table>ods.b</table>
                      <field><column_name>id</column_name><stream_name>id</stream_name></field></step>
                  </steps>
                  <order>
                    <hop><from>读A</from><to>写A</to></hop>
                    <hop><from>读B</from><to>写B</to></hop>
                  </order>
                </transformation>
                """;

        MigrationReport report = MigrationAnalyzer.analyze("two.ktr", KettleParser.parse(bytes(ktr), "two.ktr"));

        assertThat(report.tables()).hasSize(2);
        assertThat(report.tables()).extracting(TableMappingDraft::sourceTable)
                .containsExactlyInAnyOrder("a", "b");
        assertThat(report.tables()).extracting(TableMappingDraft::sinkTable)
                .containsExactlyInAnyOrder("ods.a", "ods.b");
        // 不能把 A 的列映射到 B 上（拆分必须保持配对正确）
        assertThat(report.warnings()).anySatisfy(warning ->
                assertThat(warning).contains("2 条独立的表链路"));
    }

    @Test
    @DisplayName("B25：两读一写（JOIN/合并）不产出映射，明确说无法拆分")
    void refusesToSplitMerge() {
        String ktr = """
                <?xml version="1.0"?>
                <transformation>
                  <name>merge</name>
                  <steps>
                    <step><name>读1</name><type>TableInput</type>
                      <sql>SELECT id FROM demo.a</sql></step>
                    <step><name>读2</name><type>TableInput</type>
                      <sql>SELECT id FROM demo.b</sql></step>
                    <step><name>写</name><type>TableOutput</type><table>ods.ab</table>
                      <field><column_name>id</column_name><stream_name>id</stream_name></field></step>
                  </steps>
                  <order>
                    <hop><from>读1</from><to>写</to></hop>
                    <hop><from>读2</from><to>写</to></hop>
                  </order>
                </transformation>
                """;

        MigrationReport report = MigrationAnalyzer.analyze("mg.ktr", KettleParser.parse(bytes(ktr), "mg.ktr"));

        // 关键：**不产出**映射。旧行为会拿"读1"配"写"，生成一条把 JOIN 描述成单表直连的错误草稿
        assertThat(report.tables()).isEmpty();
        assertThat(report.warnings()).anySatisfy(warning ->
                assertThat(warning).contains("2 个读取步骤").contains("无法自动拆分"));
        assertThat(report.fullyAutomated()).isFalse();
    }

    @Test
    @DisplayName("B25：跳线指向不存在的步骤时提示并继续（不因脏数据整份失败）")
    void warnsOnDanglingHop() {
        String ktr = """
                <?xml version="1.0"?>
                <transformation>
                  <name>dangling</name>
                  <steps>
                    <step><name>读</name><type>TableInput</type><sql>SELECT id FROM demo.t</sql></step>
                    <step><name>写</name><type>TableOutput</type><table>ods.t</table>
                      <field><column_name>id</column_name><stream_name>id</stream_name></field></step>
                  </steps>
                  <order>
                    <hop><from>读</from><to>写</to></hop>
                    <hop><from>读</from><to>不存在</to></hop>
                  </order>
                </transformation>
                """;

        MigrationReport report = MigrationAnalyzer.analyze("dg.ktr", KettleParser.parse(bytes(ktr), "dg.ktr"));

        assertThat(report.warnings()).anySatisfy(warning ->
                assertThat(warning).contains("不存在").contains("已忽略"));
        // 有效的那条跳线仍应正常产出映射
        assertThat(report.tables()).hasSize(1);
    }

    @Test
    @DisplayName("B25：只有读或只有写时说明原因，不产出映射")
    void warnsOnIncompleteChain() {
        String onlyRead = """
                <?xml version="1.0"?>
                <transformation>
                  <name>only-read</name>
                  <steps>
                    <step><name>读</name><type>TableInput</type><sql>SELECT id FROM demo.t</sql></step>
                  </steps>
                </transformation>
                """;
        MigrationReport a = MigrationAnalyzer.analyze("r.ktr", KettleParser.parse(bytes(onlyRead), "r.ktr"));
        assertThat(a.tables()).isEmpty();
        assertThat(a.warnings()).anySatisfy(w -> assertThat(w).contains("没有写入步骤"));

        String onlyWrite = """
                <?xml version="1.0"?>
                <transformation>
                  <name>only-write</name>
                  <steps>
                    <step><name>写</name><type>TableOutput</type><table>ods.t</table></step>
                  </steps>
                </transformation>
                """;
        MigrationReport b = MigrationAnalyzer.analyze("w.ktr", KettleParser.parse(bytes(onlyWrite), "w.ktr"));
        assertThat(b.tables()).isEmpty();
        assertThat(b.warnings()).anySatisfy(w -> assertThat(w).contains("没有读取步骤"));
    }
}
