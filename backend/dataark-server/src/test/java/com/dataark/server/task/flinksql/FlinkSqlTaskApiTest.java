package com.dataark.server.task.flinksql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dataark.engine.flinksql.FlinkSqlCompileResult;
import com.dataark.engine.flinksql.FlinkSqlOfflineCompiler;
import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.api.ErrorCodes;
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
import com.dataark.server.security.EncryptedSecret;
import com.dataark.server.task.TaskRecord;
import com.dataark.server.task.TaskRepository;
import com.dataark.server.task.TaskService;
import com.dataark.server.task.TaskStatus;
import com.dataark.server.task.TaskVersionRecord;
import com.dataark.server.task.dto.ColumnMappingRequest;
import com.dataark.server.task.dto.SaveTaskRequest;
import com.dataark.server.task.dto.TableRouteRequest;
import com.dataark.server.task.engine.CdcEngineClient;
import com.dataark.server.task.flinksql.dto.FlinkSqlSaveTaskRequest;
import com.dataark.server.task.run.RunRecord;
import com.dataark.server.task.run.RunRepository;
import com.dataark.server.task.run.RunStatus;
import com.dataark.server.task.run.TaskRunService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * Flink SQL 任务与不可变版本 API（R3-T02）。
 *
 * <p>元数据、数据源与 L4 编译器用 Mockito 隔离（本票不连接真实数据库、不跑 L4 类路径）；
 * 任务/版本表、不可变触发器、目标表独占与 server-id 检查都落在真实测试库上验证。
 * 审计仓库被 mock，用于断言动作/对象/明细不含 SQL 原文与凭据。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = "dataark.flink-sql.enabled=true")
class FlinkSqlTaskApiTest {

    private static final String VALID_SQL = """
            SELECT c.name AS customer_name, o.id AS order_id, o.customer_id, o.amount, o.status
            FROM orders o INNER JOIN customers c ON o.customer_id = c.id
            """;

    @Autowired
    private MockMvc mvc;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private TaskRepository cdcTaskRepository;
    @Autowired
    private FlinkSqlTaskService taskService;
    @Autowired
    private FlinkSqlTaskRepository flinkSqlTaskRepository;
    @Autowired
    private FlinkSqlTargetClaimService targetClaims;
    @Autowired
    private RunRepository runRepository;
    @Autowired
    private TaskRunService taskRunService;
    @Autowired
    private TaskService cdcTaskService;
    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private MetadataService metadataService;
    @MockitoBean
    private DataSourceRepository dataSourceRepository;
    @MockitoBean
    private FlinkSqlOfflineCompiler offlineCompiler;
    @MockitoBean
    private AuditLogRepository auditLogRepository;
    @MockitoBean
    private FlinkSqlRunGuard runGuard;
    @MockitoBean
    private CdcEngineClient engineClient;

    private static ColumnInfo column(String name, String type, boolean nullable, String key, int position) {
        return new ColumnInfo(name, type, nullable, null, key, null, position);
    }

    private static TableSchema mysqlSchema(String table, List<ColumnInfo> columns, List<String> pk) {
        return new TableSchema("demo", table, "BASE TABLE", null, "InnoDB", columns,
                List.of(new IndexInfo("PRIMARY", true, pk)), null, null, false);
    }

    private static TableSchema dorisSchema() {
        return dorisSchema("order_wide");
    }

    private static TableSchema dorisSchema(String table) {
        return new TableSchema("demo", table, "BASE TABLE", null, "Doris", List.of(
                column("order_id", "int", false, null, 1),
                column("customer_id", "int", false, null, 2),
                column("amount", "decimal(12,2)", false, null, 3),
                column("customer_name", "varchar(64)", false, null, 4),
                column("status", "varchar(16)", true, null, 5)),
                List.of(), new DorisKeyModel("UNIQUE", List.of("order_id"), List.of("order_id"),
                1, 1, true, false), null, false);
    }

    private static DataSourceRecord record(String id, DataSourceType type, int port, Integer httpPort) {
        return new DataSourceRecord(id, id, type,
                type == DataSourceType.MYSQL ? "mysql.local" : "doris.local",
                port, httpPort, "demo", "ark", DataSourceStatus.UP, Instant.now(), 1, null,
                Instant.now(), Instant.now(), null, null);
    }

    private TableSchema ordersSchema() {
        return mysqlSchema("orders", List.of(
                column("id", "int", false, "PRI", 1),
                column("customer_id", "int", false, null, 2),
                column("amount", "decimal(10,2)", false, null, 3),
                column("status", "varchar(16)", true, null, 4)), List.of("id"));
    }

    @BeforeEach
    void setUp() {
        clearInvocations(auditLogRepository);
        jdbcTemplate.update("DELETE FROM flink_sql_target_claim");
        jdbcTemplate.update("DELETE FROM flink_sql_task_version");
        jdbcTemplate.update("DELETE FROM flink_sql_task");
        jdbcTemplate.update("DELETE FROM sync_task_run");
        jdbcTemplate.update("DELETE FROM sync_task_version");
        jdbcTemplate.update("DELETE FROM sync_task");
        jdbcTemplate.update("DELETE FROM sync_datasource WHERE id IN ('src', 'sink', 'sink2')");
        // 数据源查找被 mock，但数据库外键仍要求真实行存在
        insertDatasource("src", "test-src", "MYSQL", "mysql.local", 3306, null);
        insertDatasource("sink", "test-sink", "DORIS", "doris.local", 9030, 8030);

        when(dataSourceRepository.findById("src"))
                .thenReturn(Optional.of(record("src", DataSourceType.MYSQL, 3306, null)));
        when(dataSourceRepository.findById("sink"))
                .thenReturn(Optional.of(record("sink", DataSourceType.DORIS, 9030, 8030)));
        when(dataSourceRepository.findSecret("src"))
                .thenReturn(Optional.of(new EncryptedSecret("ct-src", "nonce-src", "key1")));
        when(dataSourceRepository.findSecret("sink"))
                .thenReturn(Optional.of(new EncryptedSecret("ct-sink", "nonce-sink", "key1")));
        when(metadataService.readTable(eq("src"), eq("orders"))).thenReturn(ordersSchema());
        when(metadataService.readTable(eq("src"), eq("customers"))).thenReturn(
                mysqlSchema("customers", List.of(
                        column("id", "int", false, "PRI", 1),
                        column("name", "varchar(64)", false, null, 2),
                        column("tier", "varchar(8)", true, null, 3)), List.of("id")));
        when(metadataService.readTable(eq("sink"), eq("order_wide"))).thenReturn(dorisSchema());
        when(offlineCompiler.compile(anyList())).thenReturn(FlinkSqlCompileResult.passed());
        when(runGuard.hasActiveRun(org.mockito.ArgumentMatchers.anyString())).thenReturn(false);
    }

    private void insertDatasource(String id, String name, String type, String host, int port,
                                  Integer httpPort) {
        String now = Instant.now().toString();
        jdbcTemplate.update("""
                INSERT INTO sync_datasource (id, name, type, host, port, http_port, database_name,
                                              username, status, config_version, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, 'demo', 'ark', 'UP', 1, ?, ?)
                """, id, name, type, host, port, httpPort, now, now);
    }

    private String body(String name, String sql) throws Exception {
        return body(name, sql, "sink");
    }

    private String body(String name, String sql, String sinkDatasourceId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("description", "R3-T02 测试");
        body.put("sourceDatasourceId", "src");
        body.put("leftTable", "orders");
        body.put("rightTable", "customers");
        body.put("sinkDatasourceId", sinkDatasourceId);
        body.put("sinkTable", "order_wide");
        body.put("sqlText", sql);
        return objectMapper.writeValueAsString(body);
    }

    private static String countSql(String table) {
        return "SELECT COUNT(1) FROM " + table;
    }

    private String createTask(String name, String sql) throws Exception {
        return createTask(name, sql, "sink");
    }

    private String createTask(String name, String sql, String sinkDatasourceId) throws Exception {
        MvcResult result = mvc.perform(post("/api/v1/flink-sql/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(name, sql, sinkDatasourceId)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asText();
    }

    private void insertLegacyCdc(String id, String name, String serverId, boolean withCurrentVersion)
            throws Exception {
        Instant now = Instant.now();
        cdcTaskRepository.insert(new TaskRecord(id, name, null, "src", "sink",
                TaskStatus.DISABLED, 1, 1, "lenient", serverId, now, now));
        if (!withCurrentVersion) {
            return;
        }
        String specJson = """
                {"sourceDatasourceId":"src","sinkDatasourceId":"sink",
                 "sourceTables":["demo.orders"],
                 "routes":[{"sourceTable":"demo.orders","sinkTable":"demo.order_wide","columns":[]}],
                 "parallelism":1,"schemaChangeBehavior":"lenient","serverId":"%s"}
                """.formatted(serverId);
        cdcTaskRepository.insertVersion(new TaskVersionRecord(
                "taskv_" + id, id, 1, specJson, TaskRepository.checksumOf(specJson), null,
                now, "tester"));
    }

    @Test
    @DisplayName("创建/更新/版本历史：服务端派生查询模型与指纹，版本只增不改")
    void createUpdateAndImmutableVersions() throws Exception {
        MvcResult created = mvc.perform(post("/api/v1/flink-sql/tasks")
                        .contentType(MediaType.APPLICATION_JSON).content(body("订单宽表", VALID_SQL)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.currentVersion").value(1))
                .andExpect(jsonPath("$.data.currentVersionCreatedBy").isNotEmpty())
                .andExpect(jsonPath("$.data.spec.queryModel.projections").isArray())
                .andExpect(jsonPath("$.data.spec.previewSql", containsString("******")))
                .andReturn();
        JsonNode data = objectMapper.readTree(created.getResponse().getContentAsString()).path("data");
        String id = data.path("id").asText();
        assertThat(data.path("leftServerId").asText()).matches("\\d+-\\d+");
        assertThat(data.path("rightServerId").asText()).matches("\\d+-\\d+");
        assertThat(data.path("spec").path("leftFingerprint").asText()).hasSize(64);
        assertThat(data.path("spec").path("rightFingerprint").asText()).hasSize(64);
        assertThat(data.path("spec").path("targetFingerprint").asText()).hasSize(64);
        assertThat(data.path("latestChecksum").asText()).hasSize(64);
        assertThat(data.path("spec").path("previewSql").asText()).doesNotContain("secret");
        assertThat(jdbcTemplate.queryForObject(countSql("flink_sql_task"), Integer.class)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(countSql("flink_sql_task_version"), Integer.class))
                .isEqualTo(1);
        verify(auditLogRepository).record(eq("FLINK_SQL_TASK_CREATE"), eq("flink_sql_task"), eq(id),
                argThat(detail -> detail.contains("version=1")
                        && detail.contains("target=demo.order_wide")
                        && !detail.contains("SELECT") && !detail.contains("password")));

        // 读取接口：列表含当前版本快照，详情读取当前版本
        mvc.perform(get("/api/v1/flink-sql/tasks"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value(id))
                .andExpect(jsonPath("$.data[0].currentVersion").value(1))
                .andExpect(jsonPath("$.data[0].spec.sqlText").value(VALID_SQL));
        mvc.perform(get("/api/v1/flink-sql/tasks/{id}", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.name").value("订单宽表"))
                .andExpect(jsonPath("$.data.currentVersion").value(1))
                .andExpect(jsonPath("$.data.spec.queryModel.projections").isArray());

        // 更新（同名/同目标表；排除自身后允许），必须产生新版本
        String nextSql = VALID_SQL + "\n";
        mvc.perform(put("/api/v1/flink-sql/tasks/{id}", id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("订单宽表-更新", nextSql)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentVersion").value(2))
                .andExpect(jsonPath("$.data.name").value("订单宽表-更新"))
                .andExpect(jsonPath("$.data.spec.sqlText", containsString("INNER JOIN")));
        mvc.perform(get("/api/v1/flink-sql/tasks/{id}", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentVersion").value(2));

        mvc.perform(get("/api/v1/flink-sql/tasks/{id}/versions", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].version").value(2))
                .andExpect(jsonPath("$.data[1].version").value(1));
        mvc.perform(get("/api/v1/flink-sql/tasks/{id}/versions/{version}", id, 1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value(1))
                .andExpect(jsonPath("$.data.spec.sqlText").value(VALID_SQL))
                .andExpect(jsonPath("$.data.spec.leftServerId").value(data.path("leftServerId").asText()));
        verify(auditLogRepository).record(eq("FLINK_SQL_TASK_UPDATE"), eq("flink_sql_task"), eq(id),
                argThat(detail -> detail.contains("version=2")
                        && !detail.contains("SELECT") && !detail.contains("password")));

        // 版本行不可修改：数据库触发器兜底
        assertThatThrownBy(() -> jdbcTemplate.update(
                "UPDATE flink_sql_task_version SET checksum = 'tampered' WHERE task_id = ? AND version = 1",
                id))
                .hasMessageContaining("不可修改");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT checksum FROM flink_sql_task_version WHERE task_id = ? AND version = 1",
                String.class, id)).isNotEqualTo("tampered");

        // 历史版本仍可读取，删除任务后级联清理版本
        mvc.perform(delete("/api/v1/flink-sql/tasks/{id}", id)).andExpect(status().isOk());
        assertThat(jdbcTemplate.queryForObject(countSql("flink_sql_task"), Integer.class)).isZero();
        assertThat(jdbcTemplate.queryForObject(countSql("flink_sql_task_version"), Integer.class))
                .isZero();
        verify(auditLogRepository).record(eq("FLINK_SQL_TASK_DELETE"), eq("flink_sql_task"), eq(id),
                argThat(detail -> detail.contains("version=2") && !detail.contains("SELECT")));
    }

    @Test
    @DisplayName("表达式与 WHERE 版本：保存后可读，查询模型含表达式/WHERE 且预览脱敏")
    void savesExpressionAndWhereSnapshot() throws Exception {
        String sql = """
                SELECT CAST(o.amount * 2 AS DECIMAL(12,2)) AS amount,
                       o.id AS order_id,
                       CAST(CASE WHEN c.tier = 'gold' THEN c.name ELSE 'standard' END AS VARCHAR(64))
                           AS customer_name,
                       o.customer_id,
                       CAST(CASE WHEN o.status = 'PAID' THEN 'PAID' ELSE 'OTHER' END AS VARCHAR(16))
                           AS status
                FROM orders o INNER JOIN customers c ON o.customer_id = c.id
                WHERE o.status <> 'VOID' AND (o.amount >= 0 OR o.status = 'PAID')
                """;
        String id = createTask("表达式任务", sql);

        mvc.perform(get("/api/v1/flink-sql/tasks/{id}", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.spec.queryModel.where.kind").value("BINARY"))
                .andExpect(jsonPath("$.data.spec.queryModel.projections[2].expression.kind").value("CAST"))
                .andExpect(jsonPath("$.data.spec.previewSql", containsString("WHERE")))
                .andExpect(jsonPath("$.data.spec.previewSql", containsString("CASE WHEN")));
        mvc.perform(get("/api/v1/flink-sql/tasks/{id}/versions/{version}", id, 1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value(1))
                .andExpect(jsonPath("$.data.spec.queryModel.where.kind").value("BINARY"))
                .andExpect(jsonPath("$.data.spec.queryModel.projections[3].expression.kind").value("CAST"));
    }

    @Test
    @DisplayName("保存必须 PASSED：未通过的 SQL 不落库，不信任客户端派生字段")
    void saveRejectsInvalidSqlAndDoesNotPersist() throws Exception {
        String invalid = VALID_SQL + " WHERE o.amount";
        MvcResult result = mvc.perform(post("/api/v1/flink-sql/tasks")
                        .contentType(MediaType.APPLICATION_JSON).content(body("非法 SQL", invalid)))
                .andExpect(status().isBadRequest())
                .andReturn();
        String message = objectMapper.readTree(result.getResponse().getContentAsString())
                .path("message").asText();
        assertThat(message).contains("F119").contains("未通过");
        assertThat(jdbcTemplate.queryForObject(countSql("flink_sql_task"), Integer.class)).isZero();
        assertThat(jdbcTemplate.queryForObject(countSql("flink_sql_task_version"), Integer.class))
                .isZero();
        verify(auditLogRepository, org.mockito.Mockito.never())
                .record(eq("FLINK_SQL_TASK_CREATE"), org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    @DisplayName("L4 不可用（未验证）拒绝保存")
    void saveRejectsL4Unavailable() throws Exception {
        when(offlineCompiler.compile(anyList()))
                .thenReturn(FlinkSqlCompileResult.unavailable("测试环境缺少 Flink"));
        mvc.perform(post("/api/v1/flink-sql/tasks")
                        .contentType(MediaType.APPLICATION_JSON).content(body("未验证", VALID_SQL)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("L4_UNAVAILABLE")));
        assertThat(jdbcTemplate.queryForObject(countSql("flink_sql_task"), Integer.class)).isZero();
    }

    @Test
    @DisplayName("元数据读取失败拒绝保存（UNVERIFIED），不产生任务/版本")
    void saveRejectsMetadataFailure() throws Exception {
        when(metadataService.readTable(eq("src"), eq("orders")))
                .thenThrow(new RuntimeException("connection refused"));
        mvc.perform(post("/api/v1/flink-sql/tasks")
                        .contentType(MediaType.APPLICATION_JSON).content(body("元数据失败", VALID_SQL)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("UNVERIFIED")));
        assertThat(jdbcTemplate.queryForObject(countSql("flink_sql_task"), Integer.class)).isZero();
        assertThat(jdbcTemplate.queryForObject(countSql("flink_sql_task_version"), Integer.class))
                .isZero();
    }

    @Test
    @DisplayName("目标表独占：拒绝与现有 CDC 任务写同一 Doris 表，并指出冲突任务")
    void rejectsTargetConflictWithCdcTask() throws Exception {
        insertLegacyCdc("task_cdc", "存量 CDC 订单任务", "15400-15404", true);
        mvc.perform(post("/api/v1/flink-sql/tasks")
                        .contentType(MediaType.APPLICATION_JSON).content(body("Flink 冲突", VALID_SQL)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("FLINK_SQL_TARGET_CONFLICT"))
                .andExpect(jsonPath("$.message", containsString("存量 CDC 订单任务")));
        assertThat(jdbcTemplate.queryForObject(countSql("flink_sql_task"), Integer.class)).isZero();
    }

    @Test
    @DisplayName("目标表独占：两个 Flink SQL 任务不能写同一张目标表")
    void rejectsTargetConflictBetweenFlinkTasks() throws Exception {
        String firstId = createTask("第一个任务", VALID_SQL);
        mvc.perform(post("/api/v1/flink-sql/tasks")
                        .contentType(MediaType.APPLICATION_JSON).content(body("第二个任务", VALID_SQL)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("FLINK_SQL_TARGET_CONFLICT"))
                .andExpect(jsonPath("$.message", containsString("第一个任务")));
        verify(auditLogRepository).recordFailure(eq("FLINK_SQL_TASK_REJECT"),
                eq("flink_sql_task"), eq("new"),
                argThat(detail -> detail.contains("FLINK_SQL_TARGET_CONFLICT")
                        && detail.contains("第二个任务") && detail.contains("第一个任务")
                        && detail.contains("version=1")
                        && !detail.contains("password") && !detail.contains("SELECT")));
        assertThat(jdbcTemplate.queryForObject(countSql("flink_sql_task"), Integer.class)).isEqualTo(1);
        mvc.perform(get("/api/v1/flink-sql/tasks/{id}", firstId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentVersion").value(1));
    }

    @Test
    @DisplayName("目标身份包含数据源：不同 Doris 数据源上的同名表不冲突")
    void sameTableOnDifferentDatasourcesDoesNotConflict() throws Exception {
        insertDatasource("sink2", "test-sink2", "DORIS", "doris2.local", 9030, 8030);
        when(dataSourceRepository.findById("sink2"))
                .thenReturn(Optional.of(record("sink2", DataSourceType.DORIS, 9030, 8030)));
        when(metadataService.readTable(eq("sink2"), eq("order_wide"))).thenReturn(dorisSchema());

        createTask("数据源一", VALID_SQL, "sink");
        mvc.perform(post("/api/v1/flink-sql/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("数据源二", VALID_SQL, "sink2")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.sinkDatasourceId").value("sink2"));
    }

    @Test
    @DisplayName("server-id：分配两个独立区间，并跳过现有 CDC 任务占用的区间")
    void allocatesServerIdsAvoidingCdcTask() throws Exception {
        insertLegacyCdc("task_cdc", "占用 15400 的 CDC 任务", "15400-15404", false);
        mvc.perform(post("/api/v1/flink-sql/tasks")
                        .contentType(MediaType.APPLICATION_JSON).content(body("分配测试", VALID_SQL)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.leftServerId").value("15410-15414"))
                .andExpect(jsonPath("$.data.rightServerId").value("15415-15419"));
    }

    @Test
    @DisplayName("server-id：更新前复核，与后来出现的 CDC 区间重叠时 409 且不产生新版本")
    void updateRejectsServerIdConflict() throws Exception {
        String id = createTask("更新冲突", VALID_SQL);
        insertLegacyCdc("task_cdc", "后来占用 15400 的 CDC 任务", "15400-15404", false);
        mvc.perform(put("/api/v1/flink-sql/tasks/{id}", id)
                        .contentType(MediaType.APPLICATION_JSON).content(body("更新冲突", VALID_SQL)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("FLINK_SQL_SERVER_ID_CONFLICT"))
                .andExpect(jsonPath("$.message", containsString("后来占用 15400 的 CDC 任务")));
        assertThat(jdbcTemplate.queryForObject(countSql("flink_sql_task_version"), Integer.class))
                .isEqualTo(1);
    }

    @Test
    @DisplayName("删除护栏：存在活跃运行时拒绝删除（R3-T03 可扩展）")
    void deleteRejectedWhenActiveRun() throws Exception {
        String id = createTask("活跃运行", VALID_SQL);
        when(runGuard.hasActiveRun(id)).thenReturn(true);
        mvc.perform(delete("/api/v1/flink-sql/tasks/{id}", id))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("FLINK_SQL_TASK_ACTIVE_RUN"));
        assertThat(jdbcTemplate.queryForObject(countSql("flink_sql_task"), Integer.class)).isEqualTo(1);
    }

    @Test
    @DisplayName("已保存版本复验：通过时 PASSED；结构漂移返回 FAILED + F180，不改写历史版本")
    void storedValidationDetectsStructureDrift() throws Exception {
        String id = createTask("复验任务", VALID_SQL);

        mvc.perform(post("/api/v1/flink-sql/tasks/{id}/validate", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("PASSED"));
        verify(auditLogRepository).record(eq("FLINK_SQL_VALIDATE"), eq("flink_sql_task"), eq(id),
                argThat(detail -> detail.contains("version=1")
                        && !detail.contains("SELECT") && !detail.contains("password")));

        // 源表新增一列：不影响当前 SQL 的静态校验，但结构指纹已变化
        when(metadataService.readTable(eq("src"), eq("orders"))).thenReturn(
                mysqlSchema("orders", List.of(
                        column("id", "int", false, "PRI", 1),
                        column("customer_id", "int", false, null, 2),
                        column("amount", "decimal(10,2)", false, null, 3),
                        column("status", "varchar(16)", true, null, 4),
                        column("extra", "varchar(8)", true, null, 5)), List.of("id")));
        mvc.perform(post("/api/v1/flink-sql/tasks/{id}/validate", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("FAILED"))
                .andExpect(jsonPath("$.data.problems[?(@.code == 'F180')].field")
                        .value(org.hamcrest.Matchers.contains("leftTable")));
        assertThat(jdbcTemplate.queryForObject(countSql("flink_sql_task_version"), Integer.class))
                .isEqualTo(1);
    }

    @Test
    @DisplayName("目标声明：并发保存同一目标只有一个成功，失败方指出冲突任务且无部分落库")
    void concurrentSaveSameTargetOnlyOneSucceeds() throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> first = pool.submit(() -> save("并发保存A", start));
            Future<String> second = pool.submit(() -> save("并发保存B", start));
            start.countDown();
            String resultA = first.get(30, TimeUnit.SECONDS);
            String resultB = second.get(30, TimeUnit.SECONDS);

            assertThat(List.of(resultA, resultB)).anyMatch("OK"::equals);
            String failure = List.of(resultA, resultB).stream()
                    .filter(value -> !"OK".equals(value)).findFirst().orElseThrow();
            assertThat(failure).contains(ErrorCodes.FLINK_SQL_TARGET_CONFLICT);
            assertThat(jdbcTemplate.queryForObject(countSql("flink_sql_task"), Integer.class))
                    .isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject(countSql("flink_sql_task_version"), Integer.class))
                    .isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject(countSql("flink_sql_target_claim"), Integer.class))
                    .isEqualTo(1);
            String winner = jdbcTemplate.queryForObject("SELECT name FROM flink_sql_task", String.class);
            assertThat(failure).contains(winner);
        } finally {
            pool.shutdownNow();
        }
    }

    private String save(String name, CountDownLatch start) throws Exception {
        start.await();
        try {
            taskService.create(new FlinkSqlSaveTaskRequest(name, "并发保存", "src", "orders",
                    "customers", "sink", "order_wide", VALID_SQL));
            return "OK";
        } catch (ApiException e) {
            return e.code() + "|" + e.getMessage();
        }
    }

    private SaveTaskRequest cdcRequest(String name, String sinkTable,
                                       List<ColumnMappingRequest> columns,
                                       boolean partialColumnUpdate) {
        TableRouteRequest route = new TableRouteRequest("demo.orders", sinkTable, columns);
        return new SaveTaskRequest(name, "跨通道目标检查", "src", "sink", List.of(route), 1,
                "lenient", null, null, partialColumnUpdate, true);
    }

    private Map<String, Object> cdcPayload(String name, String sinkTable,
                                           List<ColumnMappingRequest> columns,
                                           boolean partialColumnUpdate) {
        Map<String, Object> route = new LinkedHashMap<>();
        route.put("sourceTable", "demo.orders");
        route.put("sinkTable", sinkTable);
        route.put("columns", columns.stream()
                .map(column -> Map.of("sourceColumn", column.sourceColumn(),
                        "sinkColumn", column.sinkColumn())).toList());
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("description", "跨通道目标审计");
        payload.put("sourceDatasourceId", "src");
        payload.put("sinkDatasourceId", "sink");
        payload.put("tables", List.of(route));
        payload.put("parallelism", 1);
        payload.put("schemaChangeBehavior", "lenient");
        payload.put("partialColumnUpdate", partialColumnUpdate);
        payload.put("sharedTableWriteAcknowledged", true);
        return payload;
    }

    private static List<ColumnMappingRequest> fullCdcColumns() {
        return List.of(
                new ColumnMappingRequest("id", "order_id"),
                new ColumnMappingRequest("customer_id", "customer_id"),
                new ColumnMappingRequest("amount", "amount"),
                new ColumnMappingRequest("status", "status"));
    }

    private static List<ColumnMappingRequest> partialCdcColumns() {
        return List.of(
                new ColumnMappingRequest("id", "order_id"),
                new ColumnMappingRequest("amount", "amount"));
    }

    private void insertCdcActiveRun(String taskId, int version) {
        Instant now = Instant.now();
        runRepository.insert(new RunRecord("run_cdc_old_" + version, taskId, version,
                "job_cdc_old", RunStatus.RUNNING, "SUBMIT", 1, null, null, null, "running",
                now, now, null, now));
    }

    private void insertLegacyFlinkSqlTargetClaim(String name, String targetTable) throws Exception {
        String taskId = "fsql_legacy_claim";
        Instant now = Instant.now();
        flinkSqlTaskRepository.insert(new FlinkSqlTaskRecord(taskId, name, null, "src", "sink",
                1, "31000-31004", "31005-31009", "tester", now, now));
        String specJson = objectMapper.writeValueAsString(Map.of(
                "sinkDatasourceId", "sink", "sinkDatabase", "demo", "sinkTable", targetTable));
        flinkSqlTaskRepository.insertVersion(new FlinkSqlTaskVersionRecord("fsqlv_" + taskId,
                taskId, 1, specJson, TaskRepository.checksumOf(specJson), null, now, "tester"));
        jdbcTemplate.update("""
                INSERT INTO flink_sql_target_claim
                    (sink_datasource_id, target_table, task_id, task_version, created_at, updated_at)
                VALUES ('sink', ?, ?, 1, ?, ?)
                """, targetTable, taskId, now.toString(), now.toString());
    }

    @Test
    @DisplayName("目标声明表：同一目标无法插入第二个 owner（数据库唯一约束兜底）")
    void targetClaimUniqueConstraintRejectsSecondOwner() throws Exception {
        createTask("唯一约束任务", VALID_SQL);
        Instant now = Instant.now();

        assertThatThrownBy(() -> jdbcTemplate.update("""
                INSERT INTO flink_sql_target_claim
                    (sink_datasource_id, target_table, task_id, task_version, created_at, updated_at)
                VALUES ('sink', 'demo.order_wide', NULL, NULL, ?, ?)
                """, now.toString(), now.toString()))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("flink_sql_target_claim");
        assertThat(jdbcTemplate.queryForObject(countSql("flink_sql_target_claim"), Integer.class))
                .isEqualTo(1);
    }

    @Test
    @DisplayName("迁移回填：历史多写入者不自动选赢家，写冲突占位并阻止新写入；重复执行幂等")
    void backfillMarksHistoricalMultiWriterConflict() throws Exception {
        Instant now = Instant.now();
        String specJson = objectMapper.writeValueAsString(Map.of(
                "sinkDatasourceId", "sink", "sinkDatabase", "demo", "sinkTable", "order_wide"));
        flinkSqlTaskRepository.insert(new FlinkSqlTaskRecord("fsql_hist_a", "历史任务A", null,
                "src", "sink", 1, "20000-20004", "20005-20009", "tester", now, now));
        flinkSqlTaskRepository.insert(new FlinkSqlTaskRecord("fsql_hist_b", "历史任务B", null,
                "src", "sink", 1, "20010-20014", "20015-20019", "tester", now, now));
        flinkSqlTaskRepository.insertVersion(new FlinkSqlTaskVersionRecord("fsqlv_hist_a",
                "fsql_hist_a", 1, specJson, TaskRepository.checksumOf(specJson), null, now, "tester"));
        flinkSqlTaskRepository.insertVersion(new FlinkSqlTaskVersionRecord("fsqlv_hist_b",
                "fsql_hist_b", 1, specJson, TaskRepository.checksumOf(specJson), null, now, "tester"));

        int first = targetClaims.reconcileAll();
        assertThat(first).isGreaterThanOrEqualTo(1);
        Map<String, Object> claim = jdbcTemplate.queryForMap("""
                SELECT task_id, task_version FROM flink_sql_target_claim
                 WHERE sink_datasource_id = 'sink' AND target_table = 'demo.order_wide'
                """);
        assertThat(claim.get("task_id")).isNull();
        assertThat(claim.get("task_version")).isNull();
        assertThat(jdbcTemplate.queryForObject(countSql("flink_sql_task"), Integer.class)).isEqualTo(2);
        assertThat(jdbcTemplate.queryForObject(countSql("flink_sql_task_version"), Integer.class))
                .isEqualTo(2);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT name FROM flink_sql_task WHERE id = 'fsql_hist_a'", String.class))
                .isEqualTo("历史任务A");

        assertThat(targetClaims.reconcileAll()).isZero();
        assertThat(jdbcTemplate.queryForObject(countSql("flink_sql_target_claim"), Integer.class))
                .isEqualTo(1);
        mvc.perform(post("/api/v1/flink-sql/tasks")
                        .contentType(MediaType.APPLICATION_JSON).content(body("抢历史目标", VALID_SQL)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ErrorCodes.FLINK_SQL_TARGET_CONFLICT))
                .andExpect(jsonPath("$.message", containsString("历史任务A")));
        assertThat(jdbcTemplate.queryForObject(countSql("flink_sql_task"), Integer.class)).isEqualTo(2);
    }

    @Test
    @DisplayName("声明重算：当前版本不再使用的孤立声明会被清理，可重试")
    void reconcileAllRemovesOrphanClaim() throws Exception {
        String taskId = createTask("孤立声明任务", VALID_SQL);
        Instant now = Instant.now();
        jdbcTemplate.update("""
                INSERT INTO flink_sql_target_claim
                    (sink_datasource_id, target_table, task_id, task_version, created_at, updated_at)
                VALUES ('sink', 'demo.order_orphan', ?, 1, ?, ?)
                """, taskId, now.toString(), now.toString());

        assertThat(targetClaims.reconcileAll()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("""
                SELECT COUNT(1) FROM flink_sql_target_claim
                 WHERE sink_datasource_id = 'sink' AND target_table = 'demo.order_orphan'
                """, Integer.class)).isZero();
        assertThat(jdbcTemplate.queryForObject(countSql("flink_sql_target_claim"), Integer.class))
                .isEqualTo(1);
    }

    @Test
    @DisplayName("CDC 保存不能绕过 Flink SQL 独占声明：共享写确认与部分列确认均 409")
    void cdcSaveRejectsFlinkSqlClaimEvenWithSharedWriteAck() throws Exception {
        createTask("Flink 独占声明", VALID_SQL);

        ApiException shared = catchThrowableOfType(
                () -> cdcTaskService.create(cdcRequest("CDC 共享写确认", "demo.order_wide",
                        fullCdcColumns(), false)), ApiException.class);
        assertThat(shared.code()).isEqualTo(ErrorCodes.FLINK_SQL_TARGET_CONFLICT);
        assertThat(shared.getMessage()).contains("Flink 独占声明");

        ApiException partial = catchThrowableOfType(
                () -> cdcTaskService.create(cdcRequest("CDC 部分列确认", "demo.order_wide",
                        partialCdcColumns(), true)), ApiException.class);
        assertThat(partial.code()).isEqualTo(ErrorCodes.FLINK_SQL_TARGET_CONFLICT);
        assertThat(partial.getMessage()).contains("Flink 独占声明");
        assertThat(jdbcTemplate.queryForObject(countSql("sync_task"), Integer.class)).isZero();
    }

    @Test
    @DisplayName("CDC 保存目标冲突写入脱敏审计（TASK_SAVE_REJECT）")
    void cdcSaveTargetConflictIsAudited() throws Exception {
        createTask("Flink 独占审计", VALID_SQL);
        mvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(cdcPayload("CDC 保存冲突审计",
                                "demo.order_wide", fullCdcColumns(), false))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ErrorCodes.FLINK_SQL_TARGET_CONFLICT))
                .andExpect(jsonPath("$.message", containsString("Flink 独占审计")));
        verify(auditLogRepository).recordFailure(eq("TASK_SAVE_REJECT"), eq("task"), eq("new"),
                argThat(detail -> detail.contains("FLINK_SQL_TARGET_CONFLICT")
                        && detail.contains("CDC 保存冲突审计")
                        && detail.contains("Flink 独占审计")
                        && detail.contains("version=1")
                        && !detail.contains("password") && !detail.contains("SELECT")));
        assertThat(jdbcTemplate.queryForObject(countSql("sync_task"), Integer.class)).isZero();
    }

    @Test
    @DisplayName("CDC 启动不能绕过 Flink SQL 独占声明：409 并写脱敏审计")
    void cdcStartRejectsFlinkSqlClaimWithAudit() throws Exception {
        when(engineClient.configured()).thenReturn(true);
        String cdcId = cdcTaskService.create(cdcRequest("CDC 启动冲突", "demo.order_wide",
                fullCdcColumns(), false)).id();
        insertLegacyFlinkSqlTargetClaim("Flink 启动独占", "demo.order_wide");

        ApiException error = catchThrowableOfType(() -> taskRunService.submit(cdcId, null),
                ApiException.class);
        assertThat(error.code()).isEqualTo(ErrorCodes.FLINK_SQL_TARGET_CONFLICT);
        assertThat(error.getMessage()).contains("Flink 启动独占");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM sync_task_run WHERE task_id = ?", Integer.class, cdcId))
                .isZero();
        verify(auditLogRepository).recordFailure(eq("TASK_RUN_REJECT"), eq("task"), eq(cdcId),
                argThat(detail -> detail.contains("FLINK_SQL_TARGET_CONFLICT")
                        && detail.contains("Flink 启动独占")
                        && !detail.contains("password") && !detail.contains("SELECT")));
    }

    @Test
    @DisplayName("Flink SQL 保存识别 CDC 活跃旧版本：CDC 换目标后旧运行仍占用原目标")
    void flinkSqlSaveSeesCdcActiveOldTarget() throws Exception {
        when(metadataService.readTable(eq("sink"), eq("order_wide_v2")))
                .thenReturn(dorisSchema("order_wide_v2"));
        String cdcId = cdcTaskService.create(cdcRequest("CDC 活跃旧版本", "demo.order_wide",
                fullCdcColumns(), false)).id();
        insertCdcActiveRun(cdcId, 1);
        cdcTaskService.update(cdcId, cdcRequest("CDC 活跃旧版本", "demo.order_wide_v2",
                fullCdcColumns(), false));

        mvc.perform(post("/api/v1/flink-sql/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("Flink 看到 CDC 活跃旧版本", VALID_SQL)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ErrorCodes.FLINK_SQL_TARGET_CONFLICT))
                .andExpect(jsonPath("$.message", containsString("CDC 活跃旧版本")))
                .andExpect(jsonPath("$.message", containsString("v1")))
                .andExpect(jsonPath("$.message", containsString("活跃运行")));
        assertThat(jdbcTemplate.queryForObject(countSql("flink_sql_task"), Integer.class)).isZero();
    }

    @Test
    @DisplayName("CDC/ETL 共享写政策不变：无 Flink SQL 声明时同表双写确认仍可保存")
    void cdcSharedWriteBetweenCdcTasksStillAllowed() {
        cdcTaskService.create(cdcRequest("CDC 共享 A", "demo.order_wide", fullCdcColumns(), false));
        cdcTaskService.create(cdcRequest("CDC 共享 B", "demo.order_wide", fullCdcColumns(), false));

        assertThat(jdbcTemplate.queryForObject(countSql("sync_task"), Integer.class)).isEqualTo(2);
        assertThat(jdbcTemplate.queryForObject(countSql("flink_sql_target_claim"), Integer.class))
                .isZero();
    }
}
