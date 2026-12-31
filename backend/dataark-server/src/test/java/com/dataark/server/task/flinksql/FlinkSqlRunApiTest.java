package com.dataark.server.task.flinksql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dataark.engine.flink.EngineException;
import com.dataark.engine.flink.JobStatus;
import com.dataark.engine.flinksql.FlinkSqlCompileResult;
import com.dataark.engine.flinksql.FlinkSqlOfflineCompiler;
import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.api.ErrorCodes;
import com.dataark.server.common.audit.AuditLogRepository;
import com.dataark.server.datasource.DataSourceRecord;
import com.dataark.server.datasource.DataSourceRepository;
import com.dataark.server.datasource.DataSourceStatus;
import com.dataark.server.datasource.DataSourceType;
import com.dataark.server.engine.cluster.ClusterEndpoint;
import com.dataark.server.engine.cluster.ClusterInstance;
import com.dataark.server.engine.cluster.ClusterStatus;
import com.dataark.server.engine.cluster.DedicatedClusterService;
import com.dataark.server.metadata.ColumnInfo;
import com.dataark.server.metadata.DorisKeyModel;
import com.dataark.server.metadata.IndexInfo;
import com.dataark.server.metadata.MetadataService;
import com.dataark.server.metadata.TableSchema;
import com.dataark.server.security.EncryptedSecret;
import com.dataark.server.security.SecretCipher;
import com.dataark.server.task.TaskService;
import com.dataark.server.task.dto.ColumnMappingRequest;
import com.dataark.server.task.dto.SaveTaskRequest;
import com.dataark.server.task.dto.TableRouteRequest;
import com.dataark.server.task.run.RunRecord;
import com.dataark.server.task.run.RunRepository;
import com.dataark.server.task.run.RunStatus;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * R3-T03 Flink SQL 运行生命周期 API 测试。
 *
 * <p>真实数据库承载任务/版本/运行表，元数据、数据源、L4、专属集群、SQL Client 运行器、密钥与审计用
 * 假实现隔离：断言“启动 → 提交 → 状态 → 取消 → 回收”、拒绝路径与凭据边界，不连接真实集群、不执行 SQL。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = "dataark.flink-sql.enabled=true")
class FlinkSqlRunApiTest {

    private static final String VALID_SQL = """
            SELECT c.name AS customer_name, o.id AS order_id, o.customer_id, o.amount, o.status
            FROM orders o INNER JOIN customers c ON o.customer_id = c.id
            """;
    private static final String JOB_ID = "0123456789abcdef0123456789abcdef";
    private static final String SOURCE_PASSWORD = "test-source-secret";
    private static final String SINK_PASSWORD = "test-sink-secret";
    private static final ClusterEndpoint ENDPOINT =
            new ClusterEndpoint("http://127.0.0.1:18999", "127.0.0.1:19000", 18999);

    @Autowired
    private MockMvc mvc;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private FlinkSqlRunRepository runRepository;
    @Autowired
    private FlinkSqlRunLifecycle lifecycle;
    @Autowired
    private FlinkSqlTargetClaimService targetClaims;
    @Autowired
    private TaskService taskService;
    @Autowired
    private RunRepository cdcRunRepository;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private ApplicationContext applicationContext;
    @TempDir
    private Path stateDir;

    @MockitoBean
    private MetadataService metadataService;
    @MockitoBean
    private DataSourceRepository dataSourceRepository;
    @MockitoBean
    private FlinkSqlOfflineCompiler offlineCompiler;
    @MockitoBean
    private AuditLogRepository auditLogRepository;
    @MockitoBean
    private DedicatedClusterService dedicatedClusters;
    @MockitoBean
    private FlinkSqlJobRunner runner;
    @MockitoBean
    private SecretCipher secretCipher;

    private static ColumnInfo column(String name, String type, boolean nullable, String key, int position) {
        return new ColumnInfo(name, type, nullable, null, key, null, position);
    }

    private static TableSchema mysqlSchema(String table, List<ColumnInfo> columns, List<String> pk) {
        return new TableSchema("demo", table, "BASE TABLE", null, "InnoDB", columns,
                List.of(new IndexInfo("PRIMARY", true, pk)), null, null, false);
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

    private ClusterInstance cluster(String runId) {
        Instant now = Instant.now();
        return new ClusterInstance("cl_test", "task", 1, runId, ClusterStatus.RUNNING,
                ENDPOINT.restUrl(), ENDPOINT.restPort(), 19000, 1L, 2L, stateDir.toString(),
                512, 512, 1, null, now, now);
    }

    @BeforeEach
    void setUp() throws Exception {
        Files.createDirectories(stateDir.resolve("lib"));
        clearInvocations(auditLogRepository, dedicatedClusters, runner, secretCipher);
        jdbcTemplate.update("DELETE FROM flink_sql_target_claim");
        jdbcTemplate.update("DELETE FROM flink_sql_run");
        jdbcTemplate.update("DELETE FROM flink_sql_task_version");
        jdbcTemplate.update("DELETE FROM flink_sql_task");
        jdbcTemplate.update("DELETE FROM sync_task_run");
        jdbcTemplate.update("DELETE FROM sync_task_version");
        jdbcTemplate.update("DELETE FROM sync_task");
        jdbcTemplate.update("DELETE FROM sync_datasource WHERE id IN ('src', 'sink')");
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
        when(secretCipher.decrypt(eq("src"), any())).thenReturn(SOURCE_PASSWORD);
        when(secretCipher.decrypt(eq("sink"), any())).thenReturn(SINK_PASSWORD);
        when(metadataService.readTable(eq("src"), eq("orders"))).thenReturn(ordersSchema());
        when(metadataService.readTable(eq("src"), eq("customers"))).thenReturn(
                mysqlSchema("customers", List.of(
                        column("id", "int", false, "PRI", 1),
                        column("name", "varchar(64)", false, null, 2),
                        column("tier", "varchar(8)", true, null, 3)), List.of("id")));
        when(metadataService.readTable(eq("sink"), eq("order_wide")))
                .thenReturn(dorisSchema("order_wide"));
        when(offlineCompiler.compile(anyList())).thenReturn(FlinkSqlCompileResult.passed());

        when(dedicatedClusters.enabled()).thenReturn(true);
        when(dedicatedClusters.activeInstances()).thenReturn(List.of());
        when(dedicatedClusters.acquire(anyString(), anyInt(), anyString(), anyInt(), anyInt(),
                eq(true)))
                .thenAnswer(invocation -> cluster(invocation.getArgument(2)).endpoint());
        when(dedicatedClusters.findByRun(anyString()))
                .thenAnswer(invocation -> Optional.of(cluster(invocation.getArgument(0))));
        when(runner.submit(anyString(), anyString(), any(ClusterEndpoint.class), any(Path.class)))
                .thenReturn(new FlinkSqlJobRunner.SubmittedJob(JOB_ID, "submitted"));
        when(runner.status(anyString(), any(ClusterEndpoint.class)))
                .thenAnswer(invocation -> new JobStatus(invocation.getArgument(0), "job", "RUNNING",
                        Instant.now(), null));
        when(runner.rootCause(anyString(), any(ClusterEndpoint.class))).thenReturn(Optional.empty());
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
        return body(name, sql, "order_wide");
    }

    private String body(String name, String sql, String sinkTable) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("description", "R3-T03 测试");
        body.put("sourceDatasourceId", "src");
        body.put("leftTable", "orders");
        body.put("rightTable", "customers");
        body.put("sinkDatasourceId", "sink");
        body.put("sinkTable", sinkTable);
        body.put("sqlText", sql);
        return objectMapper.writeValueAsString(body);
    }

    private String createTask() throws Exception {
        return createTask("订单宽表", VALID_SQL, "order_wide");
    }

    private String createTask(String name, String sql, String sinkTable) throws Exception {
        MvcResult created = mvc.perform(post("/api/v1/flink-sql/tasks")
                        .contentType(MediaType.APPLICATION_JSON).content(body(name, sql, sinkTable)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("id").asText();
    }

    private MvcResult start(String taskId) throws Exception {
        return mvc.perform(post("/api/v1/flink-sql/tasks/{id}/runs", taskId))
                .andExpect(status().isCreated()).andReturn();
    }

    private SaveTaskRequest cdcRequest(String name, String sinkTable) {
        List<ColumnMappingRequest> columns = List.of(
                new ColumnMappingRequest("id", "order_id"),
                new ColumnMappingRequest("customer_id", "customer_id"),
                new ColumnMappingRequest("amount", "amount"),
                new ColumnMappingRequest("status", "status"));
        TableRouteRequest route = new TableRouteRequest("demo.orders", sinkTable, columns);
        return new SaveTaskRequest(name, "跨通道目标检查", "src", "sink", List.of(route), 1,
                "lenient", null, null, false, true);
    }

    private void insertCdcActiveRun(String taskId, int version) {
        Instant now = Instant.now();
        cdcRunRepository.insert(new RunRecord("run_cdc_old_" + version, taskId, version,
                "job_cdc_old", RunStatus.RUNNING, "SUBMIT", 1, null, null, null, "running",
                now, now, null, now));
    }

    @Test
    @DisplayName("启动：申请专属集群、运行期渲染真实凭据并提交，响应/审计不泄露口令")
    void startSubmitsWithRealCredentialsAndNoLeak() throws Exception {
        String taskId = createTask();
        MvcResult started = start(taskId);
        JsonNode data = objectMapper.readTree(started.getResponse().getContentAsString()).path("data");
        assertThat(data.path("status").asText()).isEqualTo("RUNNING");
        assertThat(data.path("jobId").asText()).isEqualTo(JOB_ID);
        assertThat(data.path("taskVersion").asInt()).isEqualTo(1);
        assertThat(data.path("parallelism").asInt()).isEqualTo(1);
        assertThat(data.path("jobName").asText()).contains(taskId).contains("-v1-");
        assertThat(data.path("message").asText()).doesNotContain("SELECT");
        assertThat(started.getResponse().getContentAsString())
                .doesNotContain(SOURCE_PASSWORD).doesNotContain(SINK_PASSWORD);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> jobName = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Path> libDir = ArgumentCaptor.forClass(Path.class);
        verify(runner).submit(sql.capture(), jobName.capture(), eq(ENDPOINT), libDir.capture());
        assertThat(sql.getValue())
                .contains("'password' = '" + SOURCE_PASSWORD + "'")
                .contains("'password' = '" + SINK_PASSWORD + "'")
                .contains("-- 专属集群配置：execution.checkpointing.num-retained = 3")
                .contains("SET 'parallelism.default' = '1'")
                .contains("SET 'execution.checkpointing.interval' = '30s'")
                .contains("SET 'execution.checkpointing.mode' = 'EXACTLY_ONCE'")
                .contains("SET 'pipeline.name' = '" + jobName.getValue() + "'")
                .contains("sink.enable-delete")
                .contains("sink.label-prefix")
                .doesNotContain("SET 'execution.checkpointing.num-retained'");
        assertThat(libDir.getValue()).isEqualTo(stateDir.resolve("lib"));
        verify(dedicatedClusters).acquire(eq(taskId), eq(1),
                argThat(id -> id.startsWith("fsqlrun_")), eq(1), eq(3), eq(true));
        verify(auditLogRepository, atLeast(2)).record(eq("FLINK_SQL_RUN_START"), eq("flink_sql_run"),
                anyString(), argThat(detail -> !detail.contains(SOURCE_PASSWORD)
                        && !detail.contains(SINK_PASSWORD)));
        verify(auditLogRepository, atLeastOnce()).record(eq("FLINK_SQL_RUN_START"), eq("flink_sql_run"),
                anyString(), argThat(detail -> detail.contains("jobId=" + JOB_ID)));
    }

    @Test
    @DisplayName("同一任务只允许一个活跃运行；列表/详情可用且状态刷新")
    void activeRunIsExclusiveAndQueryable() throws Exception {
        String taskId = createTask();
        start(taskId);
        mvc.perform(post("/api/v1/flink-sql/tasks/{id}/runs", taskId))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ErrorCodes.FLINK_SQL_TASK_ACTIVE_RUN));
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(1) FROM flink_sql_run", Integer.class))
                .isEqualTo(1);
        verify(auditLogRepository).recordFailure(eq("FLINK_SQL_RUN_REJECT"), eq("flink_sql_task"),
                eq(taskId), argThat(detail -> detail.contains("FLINK_SQL_TASK_ACTIVE_RUN")
                        && !detail.contains(SOURCE_PASSWORD) && !detail.contains(SINK_PASSWORD)));

        mvc.perform(get("/api/v1/flink-sql/tasks/{id}/runs", taskId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].jobId").value(JOB_ID))
                .andExpect(jsonPath("$.data[0].status").value("RUNNING"));
        String runId = jdbcTemplate.queryForObject("SELECT id FROM flink_sql_run", String.class);
        mvc.perform(get("/api/v1/flink-sql/runs/{runId}", runId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(runId))
                .andExpect(jsonPath("$.data.status").value("RUNNING"));
    }

    @Test
    @DisplayName("专属集群未启用：409，不产生运行/不申请集群")
    void dedicatedDisabledRejectsWithoutRun() throws Exception {
        when(dedicatedClusters.enabled()).thenReturn(false);
        String taskId = createTask();
        mvc.perform(post("/api/v1/flink-sql/tasks/{id}/runs", taskId))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ErrorCodes.FLINK_SQL_DEDICATED_DISABLED));
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(1) FROM flink_sql_run", Integer.class))
                .isZero();
        verify(dedicatedClusters, never()).acquire(anyString(), anyInt(), anyString(), anyInt(),
                anyInt(), anyBoolean());
        verify(runner, never()).submit(anyString(), anyString(), any(ClusterEndpoint.class), any(Path.class));
        verify(auditLogRepository).recordFailure(eq("FLINK_SQL_RUN_REJECT"), eq("flink_sql_task"),
                eq(taskId), argThat(detail -> detail.contains("FLINK_SQL_DEDICATED_DISABLED")
                        && !detail.contains(SOURCE_PASSWORD) && !detail.contains(SINK_PASSWORD)));
    }

    @Test
    @DisplayName("专属集群容量不足：409，运行标记 FAILED 不伪造 RUNNING")
    void capacityFailureMarksFailed() throws Exception {
        doThrow(ApiException.conflict("专属集群内存不足（测试）"))
                .when(dedicatedClusters).acquire(anyString(), anyInt(), anyString(), anyInt(),
                        anyInt(), eq(true));
        String taskId = createTask();
        mvc.perform(post("/api/v1/flink-sql/tasks/{id}/runs", taskId))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ErrorCodes.FLINK_SQL_DEDICATED_CAPACITY))
                .andExpect(jsonPath("$.message", containsString("首期不排队")));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM flink_sql_run WHERE task_id = ?", String.class, taskId))
                .isEqualTo("FAILED");
        verify(runner, never()).submit(anyString(), anyString(), any(ClusterEndpoint.class), any(Path.class));
        verify(auditLogRepository).recordFailure(eq("FLINK_SQL_RUN_START"), eq("flink_sql_run"),
                anyString(), argThat(detail -> detail.contains("phase=cluster")
                        && !detail.contains(SOURCE_PASSWORD) && !detail.contains(SINK_PASSWORD)));
    }

    @Test
    @DisplayName("容量预检不足：409 明确错误码，不创建运行/集群，不提交且拒绝审计脱敏")
    void capacityPrecheckRejectsWithoutRunOrCluster() throws Exception {
        when(dedicatedClusters.capacityProblem()).thenReturn(Optional.of(
                "专属集群内存不足：已用 4096 MiB / 预算 4096 MiB"));
        String taskId = createTask();
        mvc.perform(post("/api/v1/flink-sql/tasks/{id}/runs", taskId))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ErrorCodes.FLINK_SQL_DEDICATED_CAPACITY))
                .andExpect(jsonPath("$.message", containsString("专属集群内存不足")))
                .andExpect(jsonPath("$.message", containsString("不排队")));
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(1) FROM flink_sql_run", Integer.class))
                .isZero();
        verify(dedicatedClusters, never()).acquire(anyString(), anyInt(), anyString(), anyInt(),
                anyInt(), anyBoolean());
        verify(runner, never()).submit(anyString(), anyString(), any(ClusterEndpoint.class), any(Path.class));
        verify(auditLogRepository).recordFailure(eq("FLINK_SQL_RUN_REJECT"), eq("flink_sql_task"),
                eq(taskId), argThat(detail -> detail.contains("FLINK_SQL_DEDICATED_CAPACITY")
                        && detail.contains("内存不足")
                        && !detail.contains(SOURCE_PASSWORD) && !detail.contains(SINK_PASSWORD)));
    }

    @Test
    @DisplayName("提交失败：保留 FAILED 记录、清理专属集群、消息脱敏且可重新启动")
    void submitFailureCleansUpAndSanitizes() throws Exception {
        when(runner.submit(anyString(), anyString(), any(ClusterEndpoint.class), any(Path.class)))
                .thenThrow(new IllegalStateException("提交异常 password=" + SOURCE_PASSWORD
                        + " secret=" + SINK_PASSWORD));
        String taskId = createTask();
        MvcResult result = start(taskId);
        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
        assertThat(data.path("status").asText()).isEqualTo("FAILED");
        assertThat(data.path("message").asText()).contains("提交失败").contains("******")
                .doesNotContain(SOURCE_PASSWORD).doesNotContain(SINK_PASSWORD);
        assertThat(result.getResponse().getContentAsString()).doesNotContain(SOURCE_PASSWORD);
        String runId = data.path("id").asText();
        verify(dedicatedClusters).releaseByRun(eq(runId), anyString());
        verify(auditLogRepository).recordFailure(eq("FLINK_SQL_RUN_START"), eq("flink_sql_run"),
                eq(runId), argThat(detail -> !detail.contains(SOURCE_PASSWORD)
                        && !detail.contains(SINK_PASSWORD)));
        // 失败后无活跃运行，可以再次启动（假运行器改为成功）
        when(runner.submit(anyString(), anyString(), any(ClusterEndpoint.class), any(Path.class)))
                .thenReturn(new FlinkSqlJobRunner.SubmittedJob(JOB_ID, "submitted"));
        JsonNode retried = objectMapper.readTree(start(taskId).getResponse().getContentAsString()).path("data");
        assertThat(retried.path("status").asText()).isEqualTo("RUNNING");
    }

    @Test
    @DisplayName("结构漂移在启动前被拒绝；不产生运行")
    void structureDriftRejectsStart() throws Exception {
        String taskId = createTask();
        when(metadataService.readTable(eq("src"), eq("orders"))).thenReturn(
                mysqlSchema("orders", List.of(
                        column("id", "int", false, "PRI", 1),
                        column("customer_id", "int", false, null, 2),
                        column("amount", "decimal(10,2)", false, null, 3),
                        column("status", "varchar(16)", true, null, 4),
                        column("extra", "varchar(8)", true, null, 5)), List.of("id")));
        mvc.perform(post("/api/v1/flink-sql/tasks/{id}/runs", taskId))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ErrorCodes.FLINK_SQL_STRUCTURE_CHANGED));
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(1) FROM flink_sql_run", Integer.class))
                .isZero();
        verify(auditLogRepository).recordFailure(eq("FLINK_SQL_RUN_REJECT"), eq("flink_sql_task"),
                eq(taskId), argThat(detail -> detail.contains("FLINK_SQL_STRUCTURE_CHANGED")
                        && !detail.contains(SOURCE_PASSWORD) && !detail.contains(SINK_PASSWORD)));
    }

    @Test
    @DisplayName("目标表在启动时被其它任务占用：409 TARGET_CONFLICT")
    void targetConflictRejectedAtStart() throws Exception {
        String taskId = createTask();
        Instant now = Instant.now();
        com.dataark.server.task.TaskRepository cdcRepo =
                applicationContext.getBean(com.dataark.server.task.TaskRepository.class);
        cdcRepo.insert(new com.dataark.server.task.TaskRecord("task_conflict", "既有 CDC", null,
                "src", "sink", com.dataark.server.task.TaskStatus.DISABLED, 1, 1, "lenient",
                "30000-30010", now, now));
        String specJson = """
                {"sourceDatasourceId":"src","sinkDatasourceId":"sink",
                 "sourceTables":["demo.orders"],
                 "routes":[{"sourceTable":"demo.orders","sinkTable":"demo.order_wide","columns":[]}],
                 "parallelism":1,"schemaChangeBehavior":"lenient","serverId":"30000-30010"}
                """;
        cdcRepo.insertVersion(new com.dataark.server.task.TaskVersionRecord("taskv_task_conflict",
                "task_conflict", 1, specJson, com.dataark.server.task.TaskRepository.checksumOf(specJson),
                null, now, "tester"));
        mvc.perform(post("/api/v1/flink-sql/tasks/{id}/runs", taskId))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ErrorCodes.FLINK_SQL_TARGET_CONFLICT));
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(1) FROM flink_sql_run", Integer.class))
                .isZero();
        verify(auditLogRepository).recordFailure(eq("FLINK_SQL_RUN_REJECT"), eq("flink_sql_task"),
                eq(taskId), argThat(detail -> detail.contains("FLINK_SQL_TARGET_CONFLICT")
                        && !detail.contains(SOURCE_PASSWORD) && !detail.contains(SINK_PASSWORD)));
    }

    @Test
    @DisplayName("停止=取消：同一专属端点 cancel、立即收敛为 CANCELED、回收集群且幂等")
    void stopCancelsAndReleasesIdempotently() throws Exception {
        String taskId = createTask();
        JsonNode started = objectMapper.readTree(start(taskId).getResponse().getContentAsString()).path("data");
        String runId = started.path("id").asText();
        when(runner.status(eq(JOB_ID), eq(ENDPOINT))).thenReturn(
                new JobStatus(JOB_ID, started.path("jobName").asText(), "CANCELED",
                        Instant.now(), Instant.now()));
        mvc.perform(post("/api/v1/flink-sql/runs/{runId}/stop", runId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("STOPPING"))
                .andExpect(jsonPath("$.data.message", containsString("已请求取消")));
        verify(runner).cancel(JOB_ID, ENDPOINT);
        lifecycle.reconcileActiveRuns();
        mvc.perform(get("/api/v1/flink-sql/runs/{runId}", runId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("CANCELED"))
                .andExpect(jsonPath("$.data.message", containsString("已请求取消")));
        verify(dedicatedClusters).releaseByRun(eq(runId), anyString());
        verify(auditLogRepository).record("FLINK_SQL_RUN_STOP", "flink_sql_run", runId,
                "jobId=" + JOB_ID + ",mode=cancel");
        mvc.perform(post("/api/v1/flink-sql/runs/{runId}/stop", runId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("CANCELED"));
        verify(runner, times(1)).cancel(JOB_ID, ENDPOINT);
    }

    @Test
    @DisplayName("目标独占：活跃旧版本仍持有原目标；运行终态后释放")
    void activeOldVersionKeepsOldTargetExclusive() throws Exception {
        when(metadataService.readTable(eq("sink"), eq("order_wide_v2")))
                .thenReturn(dorisSchema("order_wide_v2"));
        String taskId = createTask("旧版本任务", VALID_SQL, "order_wide");
        JsonNode started = objectMapper.readTree(
                start(taskId).getResponse().getContentAsString()).path("data");
        String runId = started.path("id").asText();

        // 同一任务在 v1 仍活跃时更新到 v2 的新目标：自身旧运行不应阻止本次更新。
        mvc.perform(put("/api/v1/flink-sql/tasks/{id}", taskId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("旧版本任务", VALID_SQL, "order_wide_v2")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentVersion").value(2));

        // 另一任务申领 v1 的旧目标：必须被活跃旧版本阻止，并指出任务/版本/活跃运行。
        mvc.perform(post("/api/v1/flink-sql/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("抢旧目标", VALID_SQL, "order_wide")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ErrorCodes.FLINK_SQL_TARGET_CONFLICT))
                .andExpect(jsonPath("$.message", containsString("旧版本任务")))
                .andExpect(jsonPath("$.message", containsString("v1")))
                .andExpect(jsonPath("$.message", containsString("活跃运行")));

        when(runner.status(eq(JOB_ID), eq(ENDPOINT))).thenReturn(
                new JobStatus(JOB_ID, started.path("jobName").asText(), "CANCELED",
                        Instant.now(), Instant.now()));
        mvc.perform(post("/api/v1/flink-sql/runs/{runId}/stop", runId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("STOPPING"));
        lifecycle.reconcileActiveRuns();

        // 旧运行终态后，旧目标不再被持有。
        mvc.perform(post("/api/v1/flink-sql/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("抢旧目标", VALID_SQL, "order_wide")))
                .andExpect(status().isCreated());
    }

    @Test
    @DisplayName("目标声明：回填当前版本与活跃旧版本，重复幂等；终态释放旧目标，删除释放全部")
    void targetClaimsBackfillAndLifecycleRelease() throws Exception {
        when(metadataService.readTable(eq("sink"), eq("order_wide_v2")))
                .thenReturn(dorisSchema("order_wide_v2"));
        String taskId = createTask("声明生命周期", VALID_SQL, "order_wide");
        JsonNode started = objectMapper.readTree(
                start(taskId).getResponse().getContentAsString()).path("data");
        String runId = started.path("id").asText();
        mvc.perform(put("/api/v1/flink-sql/tasks/{id}", taskId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("声明生命周期", VALID_SQL, "order_wide_v2")))
                .andExpect(status().isOk());
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM flink_sql_target_claim WHERE task_id = ?",
                Integer.class, taskId)).isEqualTo(2);

        // 模拟升级前已有数据：清空声明后全量回填，应重建当前版本 U 与活跃旧版本 T。
        jdbcTemplate.update("DELETE FROM flink_sql_target_claim");
        assertThat(targetClaims.reconcileAll()).isGreaterThanOrEqualTo(2);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM flink_sql_target_claim WHERE task_id = ?",
                Integer.class, taskId)).isEqualTo(2);
        assertThat(targetClaims.reconcileAll()).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM flink_sql_target_claim WHERE task_id = ?",
                Integer.class, taskId)).isEqualTo(2);

        when(runner.status(eq(JOB_ID), eq(ENDPOINT))).thenReturn(
                new JobStatus(JOB_ID, started.path("jobName").asText(), "CANCELED",
                        Instant.now(), Instant.now()));
        mvc.perform(post("/api/v1/flink-sql/runs/{runId}/stop", runId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("STOPPING"));
        lifecycle.reconcileActiveRuns();

        // 旧运行终态后只保留当前版本 U 的声明。
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM flink_sql_target_claim WHERE task_id = ?",
                Integer.class, taskId)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT target_table FROM flink_sql_target_claim WHERE task_id = ?",
                String.class, taskId)).isEqualTo("demo.order_wide_v2");

        mvc.perform(delete("/api/v1/flink-sql/tasks/{id}", taskId))
                .andExpect(status().isOk());
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM flink_sql_target_claim WHERE task_id = ?",
                Integer.class, taskId)).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM flink_sql_target_claim", Integer.class)).isZero();
    }

    @Test
    @DisplayName("Flink SQL 启动识别 CDC 活跃旧版本：409、不产生运行并写脱敏拒绝审计")
    void flinkSqlStartRejectsCdcActiveOldTarget() throws Exception {
        when(metadataService.readTable(eq("sink"), eq("order_wide_v2")))
                .thenReturn(dorisSchema("order_wide_v2"));
        String cdcId = taskService.create(cdcRequest("CDC 旧版本占用", "demo.order_wide")).id();
        taskService.update(cdcId, cdcRequest("CDC 旧版本占用", "demo.order_wide_v2"));
        String flinkTaskId = createTask("Flink 启动识别旧版本", VALID_SQL, "order_wide");
        // 模拟“Flink SQL 保存后，CDC 旧版本运行才出现”的并发/恢复状态。
        insertCdcActiveRun(cdcId, 1);

        mvc.perform(post("/api/v1/flink-sql/tasks/{id}/runs", flinkTaskId))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ErrorCodes.FLINK_SQL_TARGET_CONFLICT))
                .andExpect(jsonPath("$.message", containsString("CDC 旧版本占用")))
                .andExpect(jsonPath("$.message", containsString("v1")))
                .andExpect(jsonPath("$.message", containsString("活跃运行")));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM flink_sql_run WHERE task_id = ?",
                Integer.class, flinkTaskId)).isZero();
        verify(auditLogRepository).recordFailure(eq("FLINK_SQL_RUN_REJECT"), eq("flink_sql_task"),
                eq(flinkTaskId), argThat(detail -> detail.contains("FLINK_SQL_TARGET_CONFLICT")
                        && detail.contains("CDC 旧版本占用")
                        && !detail.contains("password") && !detail.contains("SELECT")));
    }

    @Test
    @DisplayName("重启中显示根因，恢复后清除旧消息")
    void restartingShowsRootCauseAndRecovery() throws Exception {
        String taskId = createTask();
        JsonNode started = objectMapper.readTree(start(taskId).getResponse().getContentAsString()).path("data");
        String runId = started.path("id").asText();
        when(runner.status(eq(JOB_ID), eq(ENDPOINT))).thenReturn(
                new JobStatus(JOB_ID, started.path("jobName").asText(), "RESTARTING",
                        Instant.now(), null));
        when(runner.rootCause(eq(JOB_ID), eq(ENDPOINT))).thenReturn(Optional.of("source restarting"));
        lifecycle.reconcileActiveRuns();
        mvc.perform(get("/api/v1/flink-sql/runs/{runId}", runId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("RUNNING"))
                .andExpect(jsonPath("$.data.flinkState").value("RESTARTING"))
                .andExpect(jsonPath("$.data.message", containsString("集群侧重启中")))
                .andExpect(jsonPath("$.data.message", containsString("source restarting")));
        when(runner.status(eq(JOB_ID), eq(ENDPOINT))).thenReturn(
                new JobStatus(JOB_ID, started.path("jobName").asText(), "RUNNING",
                        Instant.now(), null));
        when(runner.rootCause(eq(JOB_ID), eq(ENDPOINT))).thenReturn(Optional.empty());
        lifecycle.reconcileActiveRuns();
        mvc.perform(get("/api/v1/flink-sql/runs/{runId}", runId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.message", containsString("作业已恢复运行")));
    }

    @Test
    @DisplayName("运行失败：标记 FAILED、取最内层根因并脱敏、释放专属集群、审计失败事件")
    void runtimeFailureReleasesClusterAndAuditsRootCause() throws Exception {
        String taskId = createTask();
        JsonNode started = objectMapper.readTree(start(taskId).getResponse().getContentAsString()).path("data");
        String runId = started.path("id").asText();
        when(runner.status(eq(JOB_ID), eq(ENDPOINT))).thenReturn(
                new JobStatus(JOB_ID, started.path("jobName").asText(), "FAILED",
                        Instant.now(), Instant.now()));
        when(runner.rootCause(eq(JOB_ID), eq(ENDPOINT))).thenReturn(Optional.of(
                "java.sql.SQLException: Access denied for password=" + SOURCE_PASSWORD));

        lifecycle.reconcileActiveRuns();
        MvcResult result = mvc.perform(get("/api/v1/flink-sql/runs/{runId}", runId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("FAILED"))
                .andExpect(jsonPath("$.data.flinkState").value("FAILED"))
                .andExpect(jsonPath("$.data.message", containsString("Access denied")))
                .andReturn();
        assertThat(result.getResponse().getContentAsString()).doesNotContain(SOURCE_PASSWORD);
        verify(dedicatedClusters).releaseByRun(eq(runId), anyString());
        verify(auditLogRepository).recordFailure(eq("FLINK_SQL_RUN_FAILED"), eq("flink_sql_run"),
                eq(runId), argThat(detail -> detail.contains("flinkState=FAILED")
                        && !detail.contains(SOURCE_PASSWORD) && !detail.contains(SINK_PASSWORD)));
    }

    @Test
    @DisplayName("运行中作业在 Flink 侧 404：收敛 FAILED、释放专属集群并审计 jobGone")
    void jobGoneMarksFailedAndReleases() throws Exception {
        String taskId = createTask();
        JsonNode started = objectMapper.readTree(start(taskId).getResponse().getContentAsString()).path("data");
        String runId = started.path("id").asText();
        when(runner.status(eq(JOB_ID), eq(ENDPOINT)))
                .thenThrow(new EngineException("job not found", 404, null));

        lifecycle.reconcileActiveRuns();
        mvc.perform(get("/api/v1/flink-sql/runs/{runId}", runId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("FAILED"))
                .andExpect(jsonPath("$.data.message", containsString("已不存在")));
        verify(dedicatedClusters).releaseByRun(eq(runId), anyString());
        verify(auditLogRepository).recordFailure(eq("FLINK_SQL_RUN_FAILED"), eq("flink_sql_run"),
                eq(runId), argThat(detail -> detail.contains("jobGone=true")));
    }

    @Test
    @DisplayName("停止超时：STOPPING 超过 10 分钟收敛失败、释放集群并审计原因")
    void stoppingTimeoutFailsAndReleases() throws Exception {
        String taskId = createTask();
        JsonNode started = objectMapper.readTree(start(taskId).getResponse().getContentAsString()).path("data");
        String runId = started.path("id").asText();
        when(runner.status(eq(JOB_ID), eq(ENDPOINT))).thenReturn(
                new JobStatus(JOB_ID, started.path("jobName").asText(), "CANCELLING",
                        Instant.now(), null));
        mvc.perform(post("/api/v1/flink-sql/runs/{runId}/stop", runId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("STOPPING"));
        jdbcTemplate.update("UPDATE flink_sql_run SET stop_requested_at = ? WHERE id = ?",
                Instant.now().minusSeconds(11 * 60).toString(), runId);
        lifecycle.reconcileActiveRuns();

        mvc.perform(get("/api/v1/flink-sql/runs/{runId}", runId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("FAILED"))
                .andExpect(jsonPath("$.data.message", containsString("停止超时")));
        verify(dedicatedClusters).releaseByRun(eq(runId), anyString());
        verify(auditLogRepository).recordFailure(eq("FLINK_SQL_RUN_FAILED"), eq("flink_sql_run"),
                eq(runId), argThat(detail -> detail.contains("reason=stop-timeout")));
    }

    @Test
    @DisplayName("读接口只读：列表/详情不再访问 Flink 或改变运行状态")
    void readsDoNotRefreshOrMutateRun() throws Exception {
        String taskId = createTask();
        JsonNode started = objectMapper.readTree(start(taskId).getResponse().getContentAsString())
                .path("data");
        String runId = started.path("id").asText();
        clearInvocations(runner);

        mvc.perform(get("/api/v1/flink-sql/tasks/{id}/runs", taskId))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/flink-sql/runs/{runId}", runId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("RUNNING"));

        verify(runner, never()).status(anyString(), any(ClusterEndpoint.class));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM flink_sql_run WHERE id = ?", String.class, runId))
                .isEqualTo("RUNNING");
    }

    @Test
    @DisplayName("升级前遗留 STOPPING 无停止时间：首次巡检补记时间，不立即失败")
    void legacyStoppingGetsStopTimeOnFirstReconcile() throws Exception {
        String taskId = createTask();
        JsonNode started = objectMapper.readTree(start(taskId).getResponse().getContentAsString())
                .path("data");
        String runId = started.path("id").asText();
        jdbcTemplate.update("UPDATE flink_sql_run SET status = 'STOPPING', stop_requested_at = NULL "
                + "WHERE id = ?", runId);
        when(runner.status(eq(JOB_ID), eq(ENDPOINT))).thenReturn(
                new JobStatus(JOB_ID, started.path("jobName").asText(), "CANCELLING",
                        Instant.now(), null));

        lifecycle.reconcileActiveRuns();

        assertThat(jdbcTemplate.queryForObject(
                "SELECT stop_requested_at FROM flink_sql_run WHERE id = ?", String.class, runId))
                .isNotBlank();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM flink_sql_run WHERE id = ?", String.class, runId))
                .isEqualTo("STOPPING");
    }

    @Test
    @DisplayName("终态释放失败：后续巡检重试释放，不重新提交作业")
    void releaseFailureRetriedOnNextReconcile() throws Exception {
        String taskId = createTask();
        JsonNode started = objectMapper.readTree(start(taskId).getResponse().getContentAsString())
                .path("data");
        String runId = started.path("id").asText();
        when(runner.status(eq(JOB_ID), eq(ENDPOINT))).thenReturn(
                new JobStatus(JOB_ID, started.path("jobName").asText(), "FAILED",
                        Instant.now(), Instant.now()));
        doThrow(new RuntimeException("release boom")).doNothing()
                .when(dedicatedClusters).releaseByRun(eq(runId), anyString());

        lifecycle.reconcileActiveRuns();

        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM flink_sql_run WHERE id = ?", String.class, runId))
                .isEqualTo("FAILED");
        verify(dedicatedClusters, times(1)).releaseByRun(eq(runId), anyString());

        when(dedicatedClusters.activeInstances()).thenReturn(List.of(cluster(runId)));
        lifecycle.reconcileActiveRuns();

        verify(dedicatedClusters, times(2)).releaseByRun(eq(runId), anyString());
        verify(runner, times(1)).submit(anyString(), anyString(), any(ClusterEndpoint.class),
                any(Path.class));
    }

    @Test
    @DisplayName("停止中再次停止：幂等返回当前状态，不重复向 Flink 发 cancel")
    void stopWhileStoppingDoesNotCancelTwice() throws Exception {
        String taskId = createTask();
        JsonNode started = objectMapper.readTree(start(taskId).getResponse().getContentAsString()).path("data");
        String runId = started.path("id").asText();
        when(runner.status(eq(JOB_ID), eq(ENDPOINT))).thenReturn(
                new JobStatus(JOB_ID, started.path("jobName").asText(), "CANCELLING",
                        Instant.now(), null));

        mvc.perform(post("/api/v1/flink-sql/runs/{runId}/stop", runId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("STOPPING"));
        mvc.perform(post("/api/v1/flink-sql/runs/{runId}/stop", runId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("STOPPING"));

        verify(runner, times(1)).cancel(JOB_ID, ENDPOINT);
        verify(auditLogRepository, times(1)).record(eq("FLINK_SQL_RUN_STOP"), eq("flink_sql_run"),
                eq(runId), argThat(detail -> detail.contains("mode=cancel")));
    }

    @Test
    @DisplayName("SUBMITTING 无 jobId 时停止被拒：409，不 cancel，写拒绝审计")
    void stopSubmittingWithoutJobRejectsAndAudits() throws Exception {
        String taskId = createTask();
        Instant now = Instant.now();
        FlinkSqlRunRecord run = new FlinkSqlRunRecord("fsqlrun_manual", taskId, 1, null, "job",
                FlinkSqlRunStatus.SUBMITTING, "SUBMIT", 1, "已受理", null, null, null, null,
                null, "tester", now, null, null, null, now);
        runRepository.insert(run);

        mvc.perform(post("/api/v1/flink-sql/runs/{runId}/stop", "fsqlrun_manual"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ErrorCodes.CONFLICT));
        verify(runner, never()).cancel(anyString(), any(ClusterEndpoint.class));
        verify(auditLogRepository).recordFailure(eq("FLINK_SQL_RUN_REJECT"), eq("flink_sql_run"),
                eq("fsqlrun_manual"), argThat(detail -> detail.contains("没有 jobId")
                        && detail.contains("CONFLICT")
                        && !detail.contains(SOURCE_PASSWORD) && !detail.contains(SINK_PASSWORD)));
    }
}
