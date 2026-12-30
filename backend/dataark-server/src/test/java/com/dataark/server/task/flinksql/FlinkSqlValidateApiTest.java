package com.dataark.server.task.flinksql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dataark.engine.flinksql.FlinkSqlCompileResult;
import com.dataark.engine.flinksql.FlinkSqlOfflineCompiler;
import com.dataark.server.common.audit.AuditLogRepository;
import com.dataark.server.datasource.DataSourceRecord;
import com.dataark.server.datasource.DataSourceRepository;
import com.dataark.server.datasource.DataSourceStatus;
import com.dataark.server.datasource.DataSourceType;
import com.dataark.server.metadata.ColumnInfo;
import com.dataark.server.metadata.DorisKeyModel;
import com.dataark.server.metadata.IndexInfo;
import com.dataark.server.metadata.MetadataService;
import com.dataark.server.metadata.TableSchema;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Flink SQL 草稿校验 API（开关打开）。
 *
 * <p>断言的是行为：四态、稳定问题码、脱敏预览、L4 离线语句替换、审计不含 SQL/凭据；
 * 真实数据库语义留给后续真机 E2E，不用 mock 宣布“能跑”。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = "dataark.flink-sql.enabled=true")
class FlinkSqlValidateApiTest {

    private static final String VALID_SQL = """
            SELECT c.name AS customer_name, o.id AS order_id, o.customer_id, o.amount, o.status
            FROM orders o INNER JOIN customers c ON o.customer_id = c.id
            """;

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private MetadataService metadataService;

    @MockitoBean
    private DataSourceRepository dataSourceRepository;

    @MockitoBean
    private FlinkSqlOfflineCompiler offlineCompiler;

    @MockitoBean
    private AuditLogRepository auditLogRepository;

    private static ColumnInfo column(String name, String type, boolean nullable, String key, int position) {
        return new ColumnInfo(name, type, nullable, null, key, null, position);
    }

    private static TableSchema mysqlSchema(String table, List<ColumnInfo> columns, List<String> pk) {
        return new TableSchema("demo", table, "BASE TABLE", null, "InnoDB", columns,
                List.of(new IndexInfo("PRIMARY", true, pk)), null, null, false);
    }

    private static TableSchema dorisSchema() {
        return new TableSchema("demo", "order_wide", "BASE TABLE", null, "Doris", List.of(
                column("order_id", "int", false, null, 1),
                column("customer_id", "int", false, null, 2),
                column("amount", "decimal(12,2)", false, null, 3),
                column("customer_name", "varchar(64)", false, null, 4),
                column("status", "varchar(16)", true, null, 5)),
                List.of(), new DorisKeyModel("UNIQUE", List.of("order_id"), List.of("order_id"),
                1, 1, true, false), null, false);
    }

    private static DataSourceRecord record(String id, DataSourceType type, int port, Integer httpPort) {
        return new DataSourceRecord(id, id, type, type == DataSourceType.MYSQL ? "mysql.local" : "doris.local",
                port, httpPort, "demo", "ark", DataSourceStatus.UP, Instant.now(), 1, null,
                Instant.now(), Instant.now(), null, null);
    }

    @BeforeEach
    void setUp() {
        when(dataSourceRepository.findById("src"))
                .thenReturn(Optional.of(record("src", DataSourceType.MYSQL, 3306, null)));
        when(dataSourceRepository.findById("sink"))
                .thenReturn(Optional.of(record("sink", DataSourceType.DORIS, 9030, 8030)));
        when(metadataService.readTable(eq("src"), eq("orders"))).thenReturn(mysqlSchema("orders", List.of(
                column("id", "int", false, "PRI", 1),
                column("customer_id", "int", false, null, 2),
                column("amount", "decimal(10,2)", false, null, 3),
                column("status", "varchar(16)", true, null, 4)), List.of("id")));
        when(metadataService.readTable(eq("src"), eq("customers"))).thenReturn(mysqlSchema("customers", List.of(
                column("id", "int", false, "PRI", 1),
                column("name", "varchar(64)", false, null, 2),
                column("tier", "varchar(8)", true, null, 3)), List.of("id")));
        when(metadataService.readTable(eq("sink"), eq("order_wide"))).thenReturn(dorisSchema());
        when(offlineCompiler.compile(anyList())).thenReturn(FlinkSqlCompileResult.passed());
    }

    private static String body(String sql) {
        String sqlJson = Jackson2ObjectMapperBuilder.json().build().valueToTree(sql).toString();
        return """
                {"sourceDatasourceId":"src","leftTable":"orders","rightTable":"customers",
                 "sinkDatasourceId":"sink","sinkTable":"order_wide","sqlText":%s}
                """.formatted(sqlJson);
    }

    @Test
    @DisplayName("能力清单：引擎版本/类型/表达式/WHERE/禁止项来自服务端")
    void capabilities() throws Exception {
        mvc.perform(get("/api/v1/flink-sql/capabilities"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.phase").value("R3-T05"))
                .andExpect(jsonPath("$.data.types.length()").value(4))
                .andExpect(jsonPath("$.data.functions.length()").value(0))
                .andExpect(jsonPath("$.data.operators.length()").value(18))
                .andExpect(jsonPath("$.data.limits.maxSqlLength").value(8000))
                .andExpect(jsonPath("$.data.limits.parallelism").value(1))
                .andExpect(jsonPath("$.data.engine.flink").value("1.20.1"))
                .andExpect(jsonPath("$.data.expressionsSupported").value(true))
                .andExpect(jsonPath("$.data.whereSupported").value(true))
                .andExpect(jsonPath("$.data.forbidden.length()").value(11));
    }

    @Test
    @DisplayName("校验 PASSED：完整计划预览；L4 保持 delete=true 并使用目标表占位")
    void validatePassed() throws Exception {
        mvc.perform(post("/api/v1/flink-sql/validate").contentType(MediaType.APPLICATION_JSON)
                        .content(body(VALID_SQL)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("PASSED"))
                .andExpect(jsonPath("$.data.problems.length()").value(0))
                .andExpect(jsonPath("$.data.stages[0].name").value("static"))
                .andExpect(jsonPath("$.data.stages[0].passed").value(true))
                .andExpect(jsonPath("$.data.stages[1].name").value("l4"))
                .andExpect(jsonPath("$.data.stages[1].passed").value(true))
                .andExpect(jsonPath("$.data.l4.available").value(true))
                .andExpect(jsonPath("$.data.l4.compiled").value(true))
                .andExpect(jsonPath("$.data.previewSql", containsString("'connector' = 'mysql-cdc'")))
                .andExpect(jsonPath("$.data.previewSql", containsString("'connector' = 'doris'")))
                .andExpect(jsonPath("$.data.previewSql", containsString("'password' = '******'")))
                .andExpect(jsonPath("$.data.previewSql", containsString(
                        "-- 专属集群配置：execution.checkpointing.num-retained = 3")))
                .andExpect(jsonPath("$.data.previewSql", containsString(
                        "SET 'pipeline.name' = 'dataark-flink-sql-preview'")))
                .andExpect(jsonPath("$.data.previewSql", containsString(
                        "SET 'parallelism.default' = '1'")))
                .andExpect(jsonPath("$.data.previewSql", containsString(
                        "SET 'execution.checkpointing.interval' = '30s'")))
                .andExpect(jsonPath("$.data.previewSql", containsString(
                        "SET 'execution.checkpointing.mode' = 'EXACTLY_ONCE'")))
                .andExpect(jsonPath("$.data.previewSql", containsString("'sink.enable-delete' = 'true'")))
                .andExpect(jsonPath("$.data.previewSql", containsString("'sink.enable-2pc' = 'false'")))
                .andExpect(jsonPath("$.data.previewSql", containsString("'server-id' = '5401-5402'")))
                .andExpect(jsonPath("$.data.previewSql", containsString("'server-id' = '5403-5404'")));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> statements = ArgumentCaptor.forClass(List.class);
        verify(offlineCompiler).compile(statements.capture());
        assertThat(statements.getValue()).hasSize(4);
        assertThat(statements.getValue().get(2))
                .contains("'sink.enable-delete' = 'true'")
                .contains("'table.identifier' = ''")
                .doesNotContain("'table.identifier' = 'demo.order_wide'");

        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(auditLogRepository).record(eq("FLINK_SQL_VALIDATE"), eq("flink_sql_draft"),
                isNull(), detail.capture());
        assertThat(detail.getValue()).contains("status=PASSED")
                .doesNotContain("password")
                .doesNotContain("SELECT")
                .doesNotContain("******");
    }

    @Test
    @DisplayName("WHERE 已支持：校验 PASSED、预览含 WHERE 并执行 L4")
    void whereSupported() throws Exception {
        mvc.perform(post("/api/v1/flink-sql/validate").contentType(MediaType.APPLICATION_JSON)
                        .content(body(VALID_SQL + " WHERE o.id > 0")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("PASSED"))
                .andExpect(jsonPath("$.data.problems.length()").value(0))
                .andExpect(jsonPath("$.data.previewSql", containsString("WHERE")))
                .andExpect(jsonPath("$.data.previewSql", containsString("(`o`.`id` > 0)")))
                .andExpect(jsonPath("$.data.l4.available").value(true))
                .andExpect(jsonPath("$.data.l4.compiled").value(true));
        verify(offlineCompiler).compile(anyList());
    }

    @Test
    @DisplayName("WHERE 非布尔：返回 FAILED + F119，不执行 L4、无预览")
    void whereNotBooleanRejected() throws Exception {
        mvc.perform(post("/api/v1/flink-sql/validate").contentType(MediaType.APPLICATION_JSON)
                        .content(body(VALID_SQL + " WHERE o.amount")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("FAILED"))
                .andExpect(jsonPath("$.data.problems[0].code").value("F119"))
                .andExpect(jsonPath("$.data.stages[1].executed").value(false))
                .andExpect(jsonPath("$.data.previewSql").doesNotExist())
                .andExpect(jsonPath("$.data.l4.available").value(false));
        verify(offlineCompiler, never()).compile(anyList());
    }

    @Test
    @DisplayName("L4 不可用：独立四态 L4_UNAVAILABLE，带预览但绝不显示通过")
    void l4Unavailable() throws Exception {
        when(offlineCompiler.compile(anyList()))
                .thenReturn(FlinkSqlCompileResult.unavailable("测试环境缺少 Flink"));
        mvc.perform(post("/api/v1/flink-sql/validate").contentType(MediaType.APPLICATION_JSON)
                        .content(body(VALID_SQL)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("L4_UNAVAILABLE"))
                .andExpect(jsonPath("$.data.problems[0].code").value("F170"))
                .andExpect(jsonPath("$.data.stages[0].passed").value(true))
                .andExpect(jsonPath("$.data.stages[1].executed").value(true))
                .andExpect(jsonPath("$.data.stages[1].passed").value(false))
                .andExpect(jsonPath("$.data.l4.available").value(false))
                .andExpect(jsonPath("$.data.l4.compiled").value(false))
                .andExpect(jsonPath("$.data.previewSql", containsString("'password' = '******'")));
    }

    @Test
    @DisplayName("元数据读取失败：200 + UNVERIFIED（不是 500/假装通过），无预览/L4")
    void metadataFailureIsUnverified() throws Exception {
        when(metadataService.readTable(eq("src"), eq("orders")))
                .thenThrow(new IllegalStateException("connection refused"));
        mvc.perform(post("/api/v1/flink-sql/validate").contentType(MediaType.APPLICATION_JSON)
                        .content(body(VALID_SQL)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("UNVERIFIED"))
                .andExpect(jsonPath("$.data.problems[0].code").value("F160"))
                .andExpect(jsonPath("$.data.stages[0].executed").value(false))
                .andExpect(jsonPath("$.data.previewSql").doesNotExist())
                .andExpect(jsonPath("$.data.l4.available").value(false));
        verify(offlineCompiler, never()).compile(anyList());
    }

    @Test
    @DisplayName("数据源类型错误：FAILED + 稳定问题码，不读取元数据")
    void wrongDatasourceTypes() throws Exception {
        when(dataSourceRepository.findById("src"))
                .thenReturn(Optional.of(record("src", DataSourceType.DORIS, 9030, 8030)));
        mvc.perform(post("/api/v1/flink-sql/validate").contentType(MediaType.APPLICATION_JSON)
                        .content(body(VALID_SQL)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("FAILED"))
                .andExpect(jsonPath("$.data.problems[0].code").value("F161"));
        verify(offlineCompiler, never()).compile(anyList());
        verify(metadataService, never()).readTable("src", "orders");
    }
}
