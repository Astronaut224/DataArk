package com.dataark.server.reconcile;

import static org.assertj.core.api.Assertions.assertThat;

import com.dataark.server.metadata.ColumnInfo;
import com.dataark.server.metadata.TableSchema;
import com.dataark.server.task.spec.ColumnMapping;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * schema 对比判定矩阵（B22）。
 *
 * <p>这个用例集的重点不是「能报出差异」，而是**不报无害差异**：
 * 一个会把 {@code int → bigint}、{@code varchar(64) → varchar(255)} 都报出来的实现，
 * 只会训练用户忽略告警，等于没做。因此每个「应当不报」的场景都单独断言。
 */
class SchemaComparatorTest {

    // ---------------------------------------------------------------- 不报差异

    @Test
    @DisplayName("两侧类型完全相同：不报")
    void identical() {
        assertThat(compare("varchar(64)", "varchar(64)")).isEmpty();
        assertThat(compare("decimal(20,4)", "decimal(20,4)")).isEmpty();
        assertThat(compare("datetime", "datetime")).isEmpty();
        assertThat(compare("bigint", "bigint")).isEmpty();
    }

    @Test
    @DisplayName("字符串加宽：不报")
    void stringWidened() {
        assertThat(compare("varchar(64)", "varchar(255)")).isEmpty();
        assertThat(compare("text", "text")).isEmpty();
    }

    @Test
    @DisplayName("整数加宽（tinyint → int → bigint）：不报")
    void integerWidened() {
        assertThat(compare("tinyint", "int")).isEmpty();
        assertThat(compare("int", "bigint")).isEmpty();
        assertThat(compare("smallint", "bigint")).isEmpty();
    }

    @Test
    @DisplayName("DECIMAL 精度与小数位都不减：不报")
    void decimalWidened() {
        assertThat(compare("decimal(10,2)", "decimal(20,4)")).isEmpty();
        assertThat(compare("decimal(10,2)", "decimal(10,2)")).isEmpty();
    }

    @Test
    @DisplayName("时间小数位不减：不报")
    void datetimeWidened() {
        assertThat(compare("datetime(3)", "datetime(6)")).isEmpty();
        assertThat(compare("datetime", "datetime(3)")).isEmpty();
    }

    @Test
    @DisplayName("明确的跨族加宽（int → decimal、boolean ↔ tinyint(1)）：不报")
    void explicitWidening() {
        assertThat(compare("int", "decimal(20,0)")).isEmpty();
        assertThat(compare("bigint", "decimal(30,0)")).isEmpty();
        // Doris 常用 boolean，MySQL 常用 tinyint(1)：同义，不能报
        assertThat(compare("tinyint(1)", "boolean")).isEmpty();
        assertThat(compare("boolean", "tinyint(1)")).isEmpty();
    }

    @Test
    @DisplayName("读不到某侧表结构时不做检查（不能凭空报差异）")
    void missingSchemaIsNotAFinding() {
        TableSchema source = schema("orders", column("id", "bigint"));
        assertThat(SchemaComparator.compare(List.of(mapping("id", "id")), source, null)).isEmpty();
        assertThat(SchemaComparator.compare(List.of(mapping("id", "id")), null, source)).isEmpty();
    }

    @Test
    @DisplayName("列名大小写不敏感（贴近 MySQL 实际行为）")
    void columnNameCaseInsensitive() {
        TableSchema source = schema("orders", column("Order_No", "varchar(64)"));
        TableSchema sink = schema("orders", column("order_no", "varchar(64)"));
        assertThat(SchemaComparator.compare(List.of(mapping("Order_No", "order_no")), source, sink))
                .isEmpty();
    }

    // ---------------------------------------------------------------- 方言回归

    /**
     * 方言差异回归（来自真实实测）：Doris 的 information_schema 把 DECIMAL 报成
     * {@code decimalv3(p, s)}，类型名与 MySQL 不完全一样。
     *
     * <p>这些字符串是对 Doris 3.1.4 真实查询的结果，不是推测。早期解析器不认识
     * {@code decimalv3}，导致每张含 decimal 列的表都误报「类型族不同」——
     * 这正是本组用例要永久守住的边界。
     */
    @Test
    @DisplayName("方言差异：Doris decimalv3 与 MySQL decimal 不算不兼容")
    void dorisDecimalV3IsSameFamily() {
        assertThat(compare("decimal(10,2)", "decimalv3(10, 2)")).isEmpty();
        assertThat(compare("decimal(20,4)", "decimalv3(20, 4)")).isEmpty();
        assertThat(compare("decimalv3(10, 2)", "decimal(10,2)")).isEmpty();
    }

    @Test
    @DisplayName("方言差异：同名类型在两侧的不同写法不算差异")
    void dorisTypesMatchMysql() {
        // 实测：Doris 对 BIGINT 报 bigint(20)、VARCHAR 报 varchar(64)、DATETIME 报 datetime
        assertThat(compare("bigint", "bigint(20)")).isEmpty();
        assertThat(compare("varchar(64)", "varchar(64)")).isEmpty();
        assertThat(compare("datetime", "datetime")).isEmpty();
        // datev2 / datetimev2 是 Doris 新类型名
        assertThat(compare("date", "datev2")).isEmpty();
        assertThat(compare("datetime(3)", "datetimev2(3)")).isEmpty();
        // text 与 Doris string：两侧都无长度上限
        assertThat(compare("text", "string")).isEmpty();
    }

    @Test
    @DisplayName("跨版本方言：Doris 2.0.5 与 3.1.4 对同一列报不同类型名，都不该误报")
    void dorisVersionsReportDifferentNames() {
        // 实测两套真实 Doris（2026-11-25）：
        //   3.1.4-rc02：DATEV2 → datev2、JSONB → jsonb
        //   2.0.5-rc02：DATEV2 → date、  JSONB → json
        // 同一个建表语句在不同版本上读出来的类型串不同，平台必须都认，
        // 否则客户环境是 2.0.x 时 schema 对比会整表误报「类型不一致」。
        assertThat(compare("date", "date")).isEmpty();
        assertThat(compare("json", "json")).isEmpty();
        assertThat(compare("json", "jsonb")).isEmpty();
        assertThat(compare("jsonb", "json")).isEmpty();
        // 2.0.5 把 INT 报成 int(11)：与 MySQL int 同族
        assertThat(compare("int", "int(11)")).isEmpty();
        // 字符串族：string 与 varchar 都有长度上限差异时才报
        assertThat(compare("varchar(64)", "string")).isEmpty();
    }

    @Test
    @DisplayName("方言差异：MySQL bigint 到 Doris largeint 属于加宽，不报")
    void largeintIsWider() {
        assertThat(compare("bigint", "largeint")).isEmpty();
        // 反过来是收窄，必须报
        assertThat(compare("largeint", "bigint")).hasSize(1);
    }

    @Test
    @DisplayName("方言差异下收窄仍能检出（不能因为兼容方言就全部放行）")
    void narrowingStillDetectedAcrossDialects() {
        var findings = compare("varchar(64)", "varchar(8)");
        assertThat(findings).hasSize(1);
        assertThat(findings.get(0).reason()).isEqualTo(SchemaComparator.Reason.PRECISION_LOSS);
        var decimal = compare("decimal(20,4)", "decimalv3(10, 2)");
        assertThat(decimal).hasSize(1);
        assertThat(decimal.get(0).message()).contains("小数位 4 → 2");
    }

    // ---------------------------------------------------------------- 收窄告警

    @Test
    @DisplayName("字符串长度收窄：WARNING")
    void stringNarrowed() {
        var findings = compare("varchar(255)", "varchar(64)");
        assertThat(findings).hasSize(1);
        assertThat(findings.get(0).severity()).isEqualTo(SchemaComparator.Severity.WARNING);
        assertThat(findings.get(0).reason()).isEqualTo(SchemaComparator.Reason.PRECISION_LOSS);
        assertThat(findings.get(0).message()).contains("长度 255 → 64");
    }

    @Test
    @DisplayName("源端无长度上限（text）→ 目标有上限：WARNING")
    void textToVarchar() {
        var findings = compare("text", "varchar(255)");
        assertThat(findings).hasSize(1);
        assertThat(findings.get(0).message()).contains("无长度上限 → 255");
    }

    @Test
    @DisplayName("DECIMAL 小数位收窄（舍入）：WARNING")
    void decimalScaleNarrowed() {
        var findings = compare("decimal(20,4)", "decimal(20,2)");
        assertThat(findings).hasSize(1);
        assertThat(findings.get(0).severity()).isEqualTo(SchemaComparator.Severity.WARNING);
        assertThat(findings.get(0).message()).contains("小数位 4 → 2");
    }

    @Test
    @DisplayName("DECIMAL 整数位收窄（可能溢出）：WARNING")
    void decimalIntegerDigitsNarrowed() {
        var findings = compare("decimal(20,2)", "decimal(10,2)");
        assertThat(findings).hasSize(1);
        assertThat(findings.get(0).message()).contains("整数位 18 → 8");
    }

    @Test
    @DisplayName("整数位宽收窄（可能溢出）：WARNING")
    void integerNarrowed() {
        var findings = compare("bigint", "int");
        assertThat(findings).hasSize(1);
        assertThat(findings.get(0).message()).contains("整数位宽 5 → 4");
    }

    @Test
    @DisplayName("时间小数位收窄（毫秒被截掉）：WARNING")
    void datetimeNarrowed() {
        var findings = compare("datetime(6)", "datetime(3)");
        assertThat(findings).hasSize(1);
        assertThat(findings.get(0).message()).contains("时间小数位 6 → 3");
    }

    @Test
    @DisplayName("告警也带两侧类型原文，便于直接定位")
    void warningCarriesTypes() {
        var finding = compare("varchar(255)", "varchar(64)").get(0);
        assertThat(finding.sourceType()).isEqualTo("varchar(255)");
        assertThat(finding.sinkType()).isEqualTo("varchar(64)");
        assertThat(finding.columnName()).isEqualTo("name");
    }

    // ---------------------------------------------------------------- 结构性错误

    @Test
    @DisplayName("目标表缺少映射列：ERROR")
    void missingInSink() {
        TableSchema source = schema("orders", column("id", "bigint"), column("name", "varchar(64)"));
        TableSchema sink = schema("orders", column("id", "bigint"));
        var findings = SchemaComparator.compare(List.of(mapping("name", "name")), source, sink);
        assertThat(findings).hasSize(1);
        assertThat(findings.get(0).severity()).isEqualTo(SchemaComparator.Severity.ERROR);
        assertThat(findings.get(0).reason()).isEqualTo(SchemaComparator.Reason.MISSING_IN_SINK);
        assertThat(findings.get(0).message()).contains("name");
    }

    @Test
    @DisplayName("源表缺少映射列：ERROR")
    void missingInSource() {
        TableSchema source = schema("orders", column("id", "bigint"));
        TableSchema sink = schema("orders", column("id", "bigint"), column("name", "varchar(64)"));
        var findings = SchemaComparator.compare(List.of(mapping("name", "name")), source, sink);
        assertThat(findings).hasSize(1);
        assertThat(findings.get(0).reason()).isEqualTo(SchemaComparator.Reason.MISSING_IN_SOURCE);
    }

    @Test
    @DisplayName("类型族不兼容：bigint → varchar")
    void typeMismatch() {
        var findings = compare("bigint", "varchar(20)");
        assertThat(findings).hasSize(1);
        assertThat(findings.get(0).severity()).isEqualTo(SchemaComparator.Severity.ERROR);
        assertThat(findings.get(0).reason()).isEqualTo(SchemaComparator.Reason.TYPE_MISMATCH);
        assertThat(findings.get(0).message()).contains("类型不兼容");
    }

    @Test
    @DisplayName("类型族不兼容：varchar → int（会静默丢非数字值）")
    void stringToInteger() {
        assertThat(compare("varchar(20)", "int").get(0).reason())
                .isEqualTo(SchemaComparator.Reason.TYPE_MISMATCH);
    }

    @Test
    @DisplayName("DECIMAL → INT 也算不兼容（小数位会被丢弃）")
    void decimalToInteger() {
        assertThat(compare("decimal(10,2)", "int").get(0).reason())
                .isEqualTo(SchemaComparator.Reason.TYPE_MISMATCH);
    }

    // ---------------------------------------------------------------- 工具

    private List<SchemaComparator.Finding> compare(String sourceType, String sinkType) {
        TableSchema source = schema("orders", column("name", sourceType));
        TableSchema sink = schema("orders", column("name", sinkType));
        return SchemaComparator.compare(List.of(mapping("name", "name")), source, sink);
    }

    private static ColumnMapping mapping(String sourceColumn, String sinkColumn) {
        return new ColumnMapping(sourceColumn, sinkColumn);
    }

    private static ColumnInfo column(String name, String dataType) {
        return new ColumnInfo(name, dataType, true, null, null, null, 1);
    }

    private static TableSchema schema(String table, ColumnInfo... columns) {
        return new TableSchema("demo", table, "BASE TABLE", null, "OLAP",
                List.of(columns), List.of(), null, "", false);
    }
}
