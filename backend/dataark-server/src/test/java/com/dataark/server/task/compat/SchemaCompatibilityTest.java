package com.dataark.server.task.compat;

import static org.assertj.core.api.Assertions.assertThat;

import com.dataark.server.metadata.ColumnInfo;
import com.dataark.server.metadata.DorisKeyModel;
import com.dataark.server.metadata.TableSchema;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 源/目标结构兼容性比对。
 *
 * <p>覆盖现场最常踩的几类：目标表少列、列更窄、不是 UNIQUE KEY、Key 列对不上、源表无主键。
 * 这些都不该等到提交后看 Flink 日志才发现。
 */
class SchemaCompatibilityTest {

    // ------------------------------------------------------------------ 用例

    @Test
    @DisplayName("完全匹配：无 ERROR，ok=true")
    void compatibleTablesPass() {
        TableSchema source = source(
                col("id", "bigint", false, "PRI"),
                col("name", "varchar(64)", true, ""));
        TableSchema sink = doris("UNIQUE", List.of("id"),
                col("id", "bigint", false, ""),
                col("name", "varchar(64)", true, ""));

        SchemaCompatibility.Report report =
                SchemaCompatibility.compare(source, sink, List.of(pair("id"), pair("name")));

        assertThat(report.ok()).isTrue();
        assertThat(severity(report, SchemaCompatibility.Severity.ERROR)).isEmpty();
    }

    @Test
    @DisplayName("目标表少列（现场 t_order_master 场景）：ERROR 指明缺哪一列")
    void missingSinkColumnIsError() {
        TableSchema source = source(
                col("id", "bigint", false, "PRI"),
                col("case_content", "text", true, ""));
        TableSchema sink = doris("UNIQUE", List.of("id"), col("id", "bigint", false, ""));

        SchemaCompatibility.Report report =
                SchemaCompatibility.compare(source, sink, List.of(pair("id"), pair("case_content")));

        assertThat(report.ok()).isFalse();
        assertThat(report.issues())
                .anyMatch(issue -> issue.code().equals("SINK_COLUMN_MISSING")
                        && "case_content".equals(issue.column())
                        && issue.message().contains("缺少列"));
    }

    @Test
    @DisplayName("目标列更窄：ERROR（varchar 收窄 / bigint→int）")
    void narrowerSinkColumnIsError() {
        TableSchema source = source(
                col("id", "bigint", false, "PRI"),
                col("name", "varchar(128)", true, ""));
        TableSchema sink = doris("UNIQUE", List.of("id"),
                col("id", "int", false, ""),
                col("name", "varchar(10)", true, ""));

        SchemaCompatibility.Report report =
                SchemaCompatibility.compare(source, sink, List.of(pair("id"), pair("name")));

        assertThat(report.ok()).isFalse();
        assertThat(report.issues())
                .filteredOn(issue -> issue.code().equals("SINK_TYPE_MISMATCH"))
                .hasSize(2);
    }

    @Test
    @DisplayName("长文本写进 varchar：ERROR（严格模式会整批失败）")
    void textIntoVarcharIsError() {
        TableSchema source = source(
                col("id", "bigint", false, "PRI"),
                col("content", "text", true, ""));
        TableSchema sink = doris("UNIQUE", List.of("id"),
                col("id", "bigint", false, ""),
                col("content", "varchar(100)", true, ""));

        SchemaCompatibility.Report report =
                SchemaCompatibility.compare(source, sink, List.of(pair("id"), pair("content")));

        assertThat(report.ok()).isFalse();
        assertThat(report.issues()).anyMatch(issue -> issue.code().equals("SINK_TYPE_MISMATCH"));
    }

    @Test
    @DisplayName("目标不是 UNIQUE KEY：ERROR（更新/删除无法正确落库，重跑会翻倍）")
    void nonUniqueSinkIsError() {
        TableSchema source = source(col("id", "bigint", false, "PRI"));
        TableSchema sink = new TableSchema("ods", "orders", "BASE TABLE", "", "OLAP",
                List.of(col("id", "bigint", false, "")), List.of(),
                new DorisKeyModel("DUPLICATE", List.of("id"), List.of("id"), 4, 1, null, null), null, false);

        SchemaCompatibility.Report report =
                SchemaCompatibility.compare(source, sink, List.of(pair("id")));

        assertThat(report.ok()).isFalse();
        assertThat(report.issues()).anyMatch(issue -> issue.code().equals("SINK_NOT_UNIQUE_KEY"));
    }

    @Test
    @DisplayName("源表没有主键：ERROR（CDC 无法定位 UPDATE/DELETE）")
    void sourceWithoutPrimaryKeyIsError() {
        TableSchema source = source(col("id", "bigint", false, ""));
        TableSchema sink = doris("UNIQUE", List.of("id"), col("id", "bigint", false, ""));

        SchemaCompatibility.Report report =
                SchemaCompatibility.compare(source, sink, List.of(pair("id")));

        assertThat(report.issues()).anyMatch(issue -> issue.code().equals("SOURCE_NO_PRIMARY_KEY"));
    }

    @Test
    @DisplayName("目标 Key 列与源主键不一致：ERROR（不同源行会被当成同一行覆盖）")
    void sinkKeyMismatchIsError() {
        TableSchema source = source(
                col("id", "bigint", false, "PRI"),
                col("tenant_id", "bigint", false, ""));
        TableSchema sink = doris("UNIQUE", List.of("tenant_id"),
                col("id", "bigint", false, ""),
                col("tenant_id", "bigint", false, ""));

        SchemaCompatibility.Report report =
                SchemaCompatibility.compare(source, sink, List.of(pair("id"), pair("tenant_id")));

        assertThat(report.ok()).isFalse();
        assertThat(report.issues()).anyMatch(issue -> issue.code().equals("SINK_KEY_MISMATCH"));
    }

    @Test
    @DisplayName("目标多余列：NOT NULL 无默认 → WARN；可空 → INFO")
    void extraSinkColumnsAreReported() {
        TableSchema source = source(col("id", "bigint", false, "PRI"));
        TableSchema sink = doris("UNIQUE", List.of("id"),
                col("id", "bigint", false, ""),
                col("remark", "varchar(64)", false, ""),
                col("extra", "varchar(64)", true, ""));

        SchemaCompatibility.Report report =
                SchemaCompatibility.compare(source, sink, List.of(pair("id")));

        assertThat(report.ok()).as("WARN/INFO 不阻断").isTrue();
        assertThat(report.issues())
                .anyMatch(issue -> issue.code().equals("SINK_EXTRA_NOT_NULL_NO_DEFAULT")
                        && issue.severity() == SchemaCompatibility.Severity.WARN);
        assertThat(report.issues())
                .anyMatch(issue -> issue.code().equals("SINK_EXTRA_COLUMN")
                        && issue.severity() == SchemaCompatibility.Severity.INFO);
    }

    @Test
    @DisplayName("列名为空时按同名全列比对")
    void emptyMappingComparesAllColumns() {
        TableSchema source = source(
                col("id", "bigint", false, "PRI"),
                col("name", "varchar(64)", true, ""));
        TableSchema sink = doris("UNIQUE", List.of("id"),
                col("id", "bigint", false, ""),
                col("name", "varchar(64)", true, ""));

        assertThat(SchemaCompatibility.compare(source, sink, List.of()).ok()).isTrue();
    }

    @Test
    @DisplayName("时间精度收窄：ERROR；整数升级：通过")
    void datetimePrecisionAndIntWidening() {
        TableSchema source = source(
                col("id", "int", false, "PRI"),
                col("created_at", "datetime(3)", true, ""));
        TableSchema sink = doris("UNIQUE", List.of("id"),
                col("id", "bigint", false, ""),
                col("created_at", "datetime", true, ""));

        SchemaCompatibility.Report report =
                SchemaCompatibility.compare(source, sink, List.of(pair("id"), pair("created_at")));

        assertThat(report.issues())
                .anyMatch(issue -> issue.code().equals("SINK_TYPE_MISMATCH")
                        && "created_at".equals(issue.column()));
        assertThat(report.issues())
                .noneMatch(issue -> "id".equals(issue.column())
                        && issue.code().equals("SINK_TYPE_MISMATCH"));
    }

    // ------------------------------------------------------------------ 工具

    /**
     * B68：目标表用非 MoW（或开了 light delete）时，Doris 的 DELETE 会删行却报 0 行。
     * 同步本身没问题，所以是 WARN；但必须让人看见，否则修复记录的行数会被误读。
     */
    @Test
    @DisplayName("B68：目标表非 merge-on-write → WARN（删除行数不可信，但不阻断）")
    void nonMowSinkWarnsAboutDeleteCount() {
        TableSchema source = source(col("id", "bigint", false, "PRI"));
        TableSchema sink = dorisWithFlags("UNIQUE", List.of("id"), false, false,
                col("id", "bigint", false, ""));

        SchemaCompatibility.Report report =
                SchemaCompatibility.compare(source, sink, List.of(pair("id")));

        assertThat(report.ok()).as("WARN 不阻断保存/提交").isTrue();
        assertThat(report.issues()).anyMatch(issue -> issue.code().equals("SINK_DELETE_COUNT_UNRELIABLE")
                && issue.severity() == SchemaCompatibility.Severity.WARN
                && issue.message().contains("merge-on-write"));
    }

    @Test
    @DisplayName("B68：目标表开了 enable_mow_light_delete → WARN（同样是删了却报 0 行）")
    void lightDeleteSinkWarnsAboutDeleteCount() {
        TableSchema source = source(col("id", "bigint", false, "PRI"));
        TableSchema sink = dorisWithFlags("UNIQUE", List.of("id"), true, true,
                col("id", "bigint", false, ""));

        SchemaCompatibility.Report report =
                SchemaCompatibility.compare(source, sink, List.of(pair("id")));

        assertThat(report.ok()).isTrue();
        assertThat(report.issues()).anyMatch(issue -> issue.code().equals("SINK_DELETE_COUNT_UNRELIABLE")
                && issue.message().contains("light delete"));
    }

    @Test
    @DisplayName("B68：MoW 且未开 light delete → 不告警；属性未知也不告警（不制造误报）")
    void doesNotWarnWhenDeleteCountIsReliableOrUnknown() {
        TableSchema source = source(col("id", "bigint", false, "PRI"));

        TableSchema reliable = dorisWithFlags("UNIQUE", List.of("id"), true, false,
                col("id", "bigint", false, ""));
        assertThat(SchemaCompatibility.compare(source, reliable, List.of(pair("id"))).issues())
                .noneMatch(issue -> issue.code().equals("SINK_DELETE_COUNT_UNRELIABLE"));

        TableSchema unknown = dorisWithFlags("UNIQUE", List.of("id"), null, null,
                col("id", "bigint", false, ""));
        assertThat(SchemaCompatibility.compare(source, unknown, List.of(pair("id"))).issues())
                .noneMatch(issue -> issue.code().equals("SINK_DELETE_COUNT_UNRELIABLE"));
    }


    private static List<SchemaCompatibility.Issue> severity(
            SchemaCompatibility.Report report, SchemaCompatibility.Severity severity) {
        return report.issues().stream().filter(issue -> issue.severity() == severity).toList();
    }

    private static SchemaCompatibility.ColumnPair pair(String name) {
        return new SchemaCompatibility.ColumnPair(name, name);
    }

    private static ColumnInfo col(String name, String type, boolean nullable, String key) {
        return new ColumnInfo(name, type, nullable, null, key, null, 1);
    }

    private static TableSchema source(ColumnInfo... columns) {
        return new TableSchema("hg_data", "orders", "BASE TABLE", "", "InnoDB",
                List.of(columns), List.of(), null, null, false);
    }

    private static TableSchema doris(String model, List<String> keys, ColumnInfo... columns) {
        return new TableSchema("huanggang", "orders", "BASE TABLE", "", "OLAP",
                List.of(columns), List.of(),
                new DorisKeyModel(model, keys, keys, 4, 1, true, false), null, false);
    }

    /** B68 用例专用：显式指定 merge-on-write / light delete（{@code null} = 未知）。 */
    private static TableSchema dorisWithFlags(String model, List<String> keys,
                                              Boolean mergeOnWrite, Boolean lightDelete,
                                              ColumnInfo... columns) {
        return new TableSchema("huanggang", "orders", "BASE TABLE", "", "OLAP",
                List.of(columns), List.of(),
                new DorisKeyModel(model, keys, keys, 4, 1, mergeOnWrite, lightDelete), null, false);
    }
}
