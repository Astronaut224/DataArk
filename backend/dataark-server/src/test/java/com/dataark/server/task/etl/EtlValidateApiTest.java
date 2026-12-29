package com.dataark.server.task.etl;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dataark.engine.etl.L4Result;
import com.dataark.engine.etl.L4Validator;
import com.dataark.server.metadata.ColumnInfo;
import com.dataark.server.metadata.MetadataService;
import com.dataark.server.metadata.TableSchema;
import com.dataark.server.query.QueryExecutionService;
import com.dataark.server.query.dto.QueryColumn;
import com.dataark.server.query.dto.QueryResult;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * ETL 试算接口（开关打开时）。
 *
 * <p>验收要求"不能仅以 Controller 成功暴露作为交付标准"，所以这里断言的是**行为**：
 * 四态结论、结构化问题（码/字段/建议）、样本试算的过滤标记与限行。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = {"dataark.etl.enabled=true", "dataark.etl.l4-mode=required"})
class EtlValidateApiTest {

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private MetadataService metadataService;

    @MockitoBean
    private QueryExecutionService queryExecutionService;

    @MockitoBean
    private L4Validator l4Validator;

    private static TableSchema schema(List<ColumnInfo> columns) {
        return new TableSchema("db", "orders", "BASE TABLE", null, "InnoDB", columns, List.of(),
                null, null, false);
    }

    private static ColumnInfo column(String name, String type, boolean nullable, String key, int position) {
        return new ColumnInfo(name, type, nullable, null, key, null, position);
    }

    @BeforeEach
    void setUp() {
        // 源表与目标表结构不同：目标表里必须有计算列 c_out（平台不会自动建列）
        when(metadataService.readTable("src", "orders")).thenReturn(schema(List.of(
                column("id", "bigint", false, "PRI", 1),
                column("qty", "int", false, null, 2),
                column("amount", "decimal(12,4)", false, null, 3),
                column("s1", "varchar(16)", false, null, 4))));
        when(metadataService.readTable("sink", "orders")).thenReturn(schema(List.of(
                column("id", "bigint", false, "PRI", 1),
                column("qty", "int", false, null, 2),
                column("c_out", "decimal(20,6)", true, null, 3))));
        when(l4Validator.validateProjection(any(), any())).thenReturn(L4Result.passed());
    }

    private static String body(String computedExpression, String filterExpression) {
        String expression = computedExpression == null ? "" : """
                {"sinkColumn":"c_out","expression":%s}
                """.formatted(computedExpression);
        String filter = filterExpression == null ? "null" : """
                {"expression":%s}
                """.formatted(filterExpression);
        return """
                {"sourceDatasourceId":"src","sinkDatasourceId":"sink",
                 "sourceTable":"db.orders","sinkTable":"db.orders",
                 "computedColumns":[%s],"filter":%s}
                """.formatted(expression, filter);
    }

    private static final String ROUND_DIV = """
            {"type":"call","function":"ROUND","arguments":[
              {"type":"binary","operator":"DIVIDE",
               "left":{"type":"column","name":"amount"},
               "right":{"type":"literal","kind":"number","value":"2"}},
              {"type":"literal","kind":"number","value":"2"}]}""";

    @Test
    @DisplayName("能力清单：函数来自引擎白名单，前端不重复维护")
    void capabilitiesComeFromEngine() throws Exception {
        mvc.perform(get("/api/v1/etl/capabilities"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(true))
                .andExpect(jsonPath("$.data.functions[0].name").value("ROUND"))
                .andExpect(jsonPath("$.data.functions[1].name").value("UPPER"))
                .andExpect(jsonPath("$.data.forbidden.length()").value(6))
                .andExpect(jsonPath("$.data.sql.enabled").value(true))
                .andExpect(jsonPath("$.data.sql.syntax").value(
                        org.hamcrest.Matchers.containsString("单条 SELECT")))
                .andExpect(jsonPath("$.data.sql.forbidden.length()").value(6))
                .andExpect(jsonPath("$.data.limits.astVersion").value(1));
    }

    private static String sqlRequest(String sql, String extra) {
        return """
                {"sourceDatasourceId":"src","sinkDatasourceId":"sink",
                 "sourceTable":"db.orders","sinkTable":"db.orders",
                 "inputMode":"SQL","sqlText":%s%s}
                """.formatted(org.springframework.http.converter.json.Jackson2ObjectMapperBuilder
                        .json().build().valueToTree(sql).toString(), extra);
    }

    @Test
    @DisplayName("校验通过：PASSED，且带回双渲染文本与推断类型")
    void validatePassed() throws Exception {
        mvc.perform(post("/api/v1/etl/validate").contentType(MediaType.APPLICATION_JSON)
                        .content(body(ROUND_DIV, null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("PASSED"))
                .andExpect(jsonPath("$.data.columns[0].sinkColumn").value("c_out"))
                .andExpect(jsonPath("$.data.columns[0].cdcText")
                        .value("ROUND((amount / CAST(2 AS DECIMAL(12,4))), 2)"))
                .andExpect(jsonPath("$.data.columns[0].mysqlText").exists())
                .andExpect(jsonPath("$.data.columns[0].type").value("DECIMAL(12,2)"));
    }

    @Test
    @DisplayName("非法表达式：FAILED + 稳定问题码 + 字段 + 可执行建议")
    void validateFailedWithSuggestion() throws Exception {
        // 裸除法
        String bareDiv = """
                {"type":"binary","operator":"DIVIDE",
                 "left":{"type":"column","name":"amount"},
                 "right":{"type":"literal","kind":"number","value":"2"}}""";
        mvc.perform(post("/api/v1/etl/validate").contentType(MediaType.APPLICATION_JSON)
                        .content(body(bareDiv, null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("FAILED"))
                .andExpect(jsonPath("$.data.problems[0].code").value("E120"))
                .andExpect(jsonPath("$.data.problems[0].field").value("c_out"))
                .andExpect(jsonPath("$.data.problems[0].suggestion").value(
                        org.hamcrest.Matchers.containsString("ROUND(")));
    }

    @Test
    @DisplayName("过滤条件引用计算列：FAILED，且文案说明是产品边界")
    void filterReferencingComputed() throws Exception {
        String filterOnComputed = """
                {"type":"binary","operator":"GT",
                 "left":{"type":"column","name":"c_out"},
                 "right":{"type":"literal","kind":"number","value":"0"}}""";
        mvc.perform(post("/api/v1/etl/validate").contentType(MediaType.APPLICATION_JSON)
                        .content(body(ROUND_DIV, filterOnComputed)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("FAILED"))
                .andExpect(jsonPath("$.data.problems[0].code").value("E310"))
                .andExpect(jsonPath("$.data.problems[0].message")
                        .value(org.hamcrest.Matchers.containsString("不是 Flink CDC 引擎限制")));
    }

    @Test
    @DisplayName("L4 不可用：状态必须是 L4_UNAVAILABLE，不能显示为通过")
    void l4UnavailableIsNotPassed() throws Exception {
        when(l4Validator.validateProjection(any(), any()))
                .thenReturn(L4Result.unavailable("未配置 CDC 依赖目录"));
        mvc.perform(post("/api/v1/etl/validate").contentType(MediaType.APPLICATION_JSON)
                        .content(body(ROUND_DIV, null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("L4_UNAVAILABLE"))
                .andExpect(jsonPath("$.data.l4.available").value(false));
    }

    @Test
    @DisplayName("L4 编译失败：状态 FAILED，并带 E201 建议")
    void l4Rejected() throws Exception {
        when(l4Validator.validateProjection(any(), any()))
                .thenReturn(L4Result.rejected("No applicable constructor/method found"));
        mvc.perform(post("/api/v1/etl/validate").contentType(MediaType.APPLICATION_JSON)
                        .content(body(ROUND_DIV, null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("FAILED"))
                .andExpect(jsonPath("$.data.l4.compiled").value(false));
    }

    @Test
    @DisplayName("样本试算：只回显被引用列，标注每行是否通过过滤，并限制行数")
    void sampleTrial() throws Exception {
        // 列序 = 被引用源列（计算列用到 amount，过滤用到 qty）+ 计算列 + 过滤标记
        when(queryExecutionService.preview(anyString(), anyString(), anyString(), any()))
                .thenReturn(new QueryResult(
                        List.of(new QueryColumn("amount", "DECIMAL"),
                                new QueryColumn("qty", "INT"),
                                new QueryColumn("c_out", "DECIMAL"),
                                new QueryColumn("__etl_filter_passed", "BIGINT")),
                        List.of(List.of("10.5000", 10, "5.250000", 1L),
                                List.of("2.5000", -7, "1.250000", 0L)),
                        2, false, 3L, List.of()));

        String filter = """
                {"type":"binary","operator":"GT",
                 "left":{"type":"column","name":"qty"},
                 "right":{"type":"literal","kind":"number","value":"0"}}""";
        String request = """
                {"sourceDatasourceId":"src","sinkDatasourceId":"sink",
                 "sourceTable":"db.orders","sinkTable":"db.orders",
                 "computedColumns":[{"sinkColumn":"c_out","expression":%s}],
                 "filter":{"expression":%s},"sampleTrial":true,"sampleLimit":999}
                """.formatted(ROUND_DIV, filter);

        mvc.perform(post("/api/v1/etl/validate").contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("PASSED"))
                .andExpect(jsonPath("$.data.trial.rows.length()").value(2))
                .andExpect(jsonPath("$.data.trial.rows[0].filterPassed").value(true))
                .andExpect(jsonPath("$.data.trial.rows[1].filterPassed").value(false))
                .andExpect(jsonPath("$.data.trial.rows[0].source.amount").value("10.5000"))
                .andExpect(jsonPath("$.data.trial.rows[0].computed.c_out").value("5.250000"));
    }

    @Test
    @DisplayName("SQL 模式校验：返回全部输出列、过滤与规范化 SQL")
    void sqlModeReturnsDerivedResultAndRenderedColumns() throws Exception {
        String request = sqlRequest("""
                SELECT id, qty, ROUND(amount / 2, 2) AS c_out
                FROM db.orders
                WHERE qty > 0
                """, "");

        mvc.perform(post("/api/v1/etl/validate").contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("PASSED"))
                .andExpect(jsonPath("$.data.columns.length()").value(3))
                .andExpect(jsonPath("$.data.columns[0].sinkColumn").value("id"))
                .andExpect(jsonPath("$.data.columns[2].sinkColumn").value("c_out"))
                .andExpect(jsonPath("$.data.columns[2].cdcText").value(
                        "ROUND((amount / CAST(2 AS DECIMAL(12,4))), 2)"))
                .andExpect(jsonPath("$.data.filter.cdcText").value(
                        "(CAST(qty AS BIGINT) > CAST(0 AS BIGINT))"))
                .andExpect(jsonPath("$.data.sql.normalizedSql").value(
                        org.hamcrest.Matchers.containsString("FROM db.orders WHERE")))
                .andExpect(jsonPath("$.data.sql.outputs.length()").value(3))
                .andExpect(jsonPath("$.data.sql.outputs[0].computed").value(false))
                .andExpect(jsonPath("$.data.sql.outputs[2].computed").value(true));
    }

    @Test
    @DisplayName("SQL 模式：不采信客户端计算列/过滤，只以服务端重新编译结果为准")
    void sqlModeIgnoresClientDerivedFields() throws Exception {
        String request = sqlRequest(
                "SELECT id, qty, ROUND(amount / 2, 2) AS c_out FROM db.orders",
                ",\"computedColumns\":[{\"sinkColumn\":\"c_out\","
                        + "\"expression\":{\"type\":\"column\",\"name\":\"amount\"}}],"
                        + "\"filter\":{\"expression\":{\"type\":\"column\",\"name\":\"qty\"}}");

        mvc.perform(post("/api/v1/etl/validate").contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("PASSED"))
                .andExpect(jsonPath("$.data.columns[2].cdcText").value(
                        "ROUND((amount / CAST(2 AS DECIMAL(12,4))), 2)"))
                .andExpect(jsonPath("$.data.filter").doesNotExist());
    }

    @Test
    @DisplayName("SQL 模式：目标写入列未覆盖时 FAILED，带 E405 与可执行建议")
    void sqlModeMissingTargetCoverage() throws Exception {
        String request = sqlRequest("SELECT id, qty FROM db.orders", "");
        mvc.perform(post("/api/v1/etl/validate").contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("FAILED"))
                .andExpect(jsonPath("$.data.problems[0].code").value("E405"))
                .andExpect(jsonPath("$.data.problems[0].suggestion").value(
                        org.hamcrest.Matchers.containsString("覆盖所有目标写入列")));
    }

    @Test
    @DisplayName("SQL 模式试算：展示全部输出列（映射 + 计算）与每行过滤标记")
    void sqlModeSampleTrialShowsAllOutputs() throws Exception {
        when(queryExecutionService.preview(anyString(), anyString(), anyString(), any()))
                .thenReturn(new QueryResult(
                        List.of(new QueryColumn("amount", "DECIMAL"),
                                new QueryColumn("qty", "INT"),
                                new QueryColumn("id", "BIGINT"),
                                new QueryColumn("qty", "INT"),
                                new QueryColumn("c_out", "DECIMAL"),
                                new QueryColumn("__etl_filter_passed", "BIGINT")),
                        List.of(List.of("10.5000", 10, 100L, 10, "5.250000", 1L)),
                        1, false, 1L, List.of()));
        String request = sqlRequest("""
                SELECT id, qty, ROUND(amount / 2, 2) AS c_out
                FROM db.orders
                WHERE qty > 0
                """, ",\"sampleTrial\":true,\"sampleLimit\":999");

        mvc.perform(post("/api/v1/etl/validate").contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("PASSED"))
                .andExpect(jsonPath("$.data.trial.computedColumns.length()").value(3))
                .andExpect(jsonPath("$.data.trial.computedColumns[0]").value("id"))
                .andExpect(jsonPath("$.data.trial.computedColumns[2]").value("c_out"))
                .andExpect(jsonPath("$.data.trial.rows[0].computed.id").value(100))
                .andExpect(jsonPath("$.data.trial.rows[0].computed.c_out").value("5.250000"))
                .andExpect(jsonPath("$.data.trial.rows[0].filterPassed").value(true));
    }
}
