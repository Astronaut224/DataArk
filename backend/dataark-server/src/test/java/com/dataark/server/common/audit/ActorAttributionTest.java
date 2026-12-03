package com.dataark.server.common.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dataark.engine.flink.ClusterOverview;
import com.dataark.engine.flink.JobStatus;
import com.dataark.server.task.engine.CdcEngineClient;
import com.dataark.server.task.run.TaskRunService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 操作者归属验收（B41）。
 *
 * <p>要证明的不是「代码里读了用户名」，而是三条可被审计信赖的性质：
 * <ol>
 *   <li><b>真实归属</b>：不同用户做同一动作，审计里出现不同的 actor，且等于其登录名；</li>
 *   <li><b>不可伪造</b>：actor 只来自服务端会话，请求头改不动；保留字不能被注册成用户名；</li>
 *   <li><b>不可串味</b>：后台线程记 {@code system} 而不是「上一个请求的人」，
 *       且请求结束后线程上下文必须清空（Servlet 线程是复用的）。</li>
 * </ol>
 *
 * <p>这里**显式开启鉴权**（其它接口测试靠 {@code auth-disabled=true} 免 token），
 * 因为归属的前提就是有人在登录。
 */
@SpringBootTest(properties = {
        "dataark.security.auth-disabled=false",
        "dataark.security.admin-username=admin",
        "dataark.security.admin-password=Test-Admin-Pass-1"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ActorAttributionTest {

    private static final String ADMIN = "admin";
    private static final String ADMIN_PASSWORD = "Test-Admin-Pass-1";
    private static final int TOTAL_SLOTS = 1;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private TaskRunService runService;

    @MockitoBean
    private CdcEngineClient engineClient;

    private final AtomicInteger usedSlots = new AtomicInteger();

    @BeforeEach
    void resetEngine() {
        jdbcTemplate.update("DELETE FROM sync_task_run");
        usedSlots.set(0);
        when(engineClient.configured()).thenReturn(true);
        when(engineClient.clusterOverview()).thenAnswer(invocation -> new ClusterOverview(
                1, TOTAL_SLOTS, Math.max(0, TOTAL_SLOTS - usedSlots.get()), usedSlots.get(), "1.20.1"));
        when(engineClient.submit(any(Path.class), isNull())).thenAnswer(invocation -> {
            usedSlots.incrementAndGet();
            return new CdcEngineClient.SubmittedJob(
                    "job_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                    "Pipeline has been submitted");
        });
        when(engineClient.status(any())).thenReturn(new JobStatus("x", "x", "RUNNING", Instant.now(), null));
    }

    @Test
    @DisplayName("数据源写操作记真实用户，而不是 system")
    void recordsRealActorForDatasourceCreate() throws Exception {
        String token = login(ADMIN, ADMIN_PASSWORD);
        String id = createDatasource(token, "attr-" + UUID.randomUUID());

        Map<String, Object> row = latestAudit("DATASOURCE_CREATE", id);
        assertThat(row.get("actor")).isEqualTo(ADMIN);
        assertThat(row.get("result")).isEqualTo(AuditLogRepository.SUCCESS);
    }

    @Test
    @DisplayName("换个人做同样的事，审计里的 actor 就跟着变（不是写死的常量）")
    void differentUsersAreAttributedToThemselves() throws Exception {
        String adminToken = login(ADMIN, ADMIN_PASSWORD);
        String bob = "bob-" + UUID.randomUUID().toString().substring(0, 8);
        createUser(adminToken, bob, "Operator-Pass-9", "OPERATOR");

        String bobToken = login(bob, "Operator-Pass-9");
        String byBob = createDatasource(bobToken, "attr-bob-" + UUID.randomUUID());
        String byAdmin = createDatasource(adminToken, "attr-admin-" + UUID.randomUUID());

        assertThat(latestAudit("DATASOURCE_CREATE", byBob).get("actor")).isEqualTo(bob);
        assertThat(latestAudit("DATASOURCE_CREATE", byAdmin).get("actor")).isEqualTo(ADMIN);
    }

    @Test
    @DisplayName("任务版本快照的 created_by 记真实用户（界面「操作者」列不再是 system）")
    void recordsRealActorIntoTaskVersion() throws Exception {
        String adminToken = login(ADMIN, ADMIN_PASSWORD);
        String carol = "carol-" + UUID.randomUUID().toString().substring(0, 8);
        createUser(adminToken, carol, "Operator-Pass-9", "OPERATOR");
        String carolToken = login(carol, "Operator-Pass-9");

        String taskId = createTask(carolToken, "attr-task-" + UUID.randomUUID());

        MvcResult versions = mockMvc.perform(get("/api/v1/tasks/{id}/versions", taskId)
                        .header("Authorization", "Bearer " + carolToken))
                .andExpect(status().isOk())
                .andReturn();
        String createdBy = objectMapper.readTree(versions.getResponse().getContentAsString())
                .path("data").get(0).path("createdBy").asText();
        assertThat(createdBy).as("版本快照的操作者必须是 Carol 本人").isEqualTo(carol);
    }

    @Test
    @DisplayName("登录成功时还没有会话，但审计仍记成登录的那个人")
    void loginSuccessIsAttributedWithoutSession() throws Exception {
        String amy = "amy-" + UUID.randomUUID().toString().substring(0, 8);
        createUser(login(ADMIN, ADMIN_PASSWORD), amy, "Operator-Pass-9", "OPERATOR");
        login(amy, "Operator-Pass-9");

        String userId = jdbcTemplate.queryForObject(
                "SELECT id FROM sync_user WHERE username = ?", String.class, amy);
        Map<String, Object> row = latestAudit("LOGIN_SUCCESS", userId);
        assertThat(row.get("actor")).as("登录接口是公开的，过滤器只能给 anonymous，必须由登录流程显式覆盖")
                .isEqualTo(amy);
    }

    @Test
    @DisplayName("已存在账号密码错误：记为 FAILED，且归属到该账号")
    void failedLoginForKnownUserIsAttributedAndMarkedFailed() throws Exception {
        String dave = "dave-" + UUID.randomUUID().toString().substring(0, 8);
        createUser(login(ADMIN, ADMIN_PASSWORD), dave, "Operator-Pass-9", "OPERATOR");

        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("username", dave, "password", "wrong-password"))))
                .andExpect(status().isUnauthorized());

        Map<String, Object> row = jdbcTemplate.queryForList(
                "SELECT actor, action, result, detail FROM sync_audit_log"
                        + " WHERE action = 'LOGIN_FAILED' ORDER BY id DESC LIMIT 1").get(0);
        assertThat(row.get("actor")).isEqualTo(dave);
        assertThat(row.get("result")).as("登录失败不能记成 SUCCESS").isEqualTo(AuditLogRepository.FAILED);
        assertThat(String.valueOf(row.get("detail"))).contains("BAD_PASSWORD");
    }

    @Test
    @DisplayName("账号不存在：actor 记 anonymous，输入脱敏（不把可能的密码原样存进审计）")
    void failedLoginForUnknownUserStaysAnonymousAndMasked() throws Exception {
        // 模拟「用户把密码打进用户名框」——审计表不能变成第二个凭据存放点
        String passwordLike = "Secr3t-Pass-" + UUID.randomUUID().toString().substring(0, 6);
        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("username", passwordLike, "password", passwordLike))))
                .andExpect(status().isUnauthorized());

        Map<String, Object> row = jdbcTemplate.queryForList(
                "SELECT actor, detail FROM sync_audit_log"
                        + " WHERE action = 'LOGIN_FAILED' ORDER BY id DESC LIMIT 1").get(0);
        assertThat(row.get("actor")).isEqualTo(ActorContext.ANONYMOUS);
        assertThat(String.valueOf(row.get("detail")))
                .as("原始输入必须脱敏").doesNotContain(passwordLike);
    }

    @Test
    @DisplayName("后台推进（调度线程）记 system，不会沿用上一个请求的用户")
    void backgroundDrainIsAttributedToSystem() throws Exception {
        String token = login(ADMIN, ADMIN_PASSWORD);
        String first = createTask(token, "attr-qA-" + UUID.randomUUID());
        String second = createTask(token, "attr-qB-" + UUID.randomUUID());

        // 唯一 slot 被第一个任务占住 → 第二个排队
        mockMvc.perform(post("/api/v1/tasks/{id}/submit", first)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isCreated());
        mockMvc.perform(post("/api/v1/tasks/{id}/submit", second)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value("QUEUED"));

        // 释放 slot 后由「调度线程」推进：这里在测试线程直接调 drainQueue，
        // 与 RunQueueScheduler 调用的是同一个入口，且没有任何请求上下文。
        usedSlots.set(0);
        assertThat(runService.drainQueue()).isEqualTo(1);

        Map<String, Object> row = latestAudit("TASK_DEQUEUE", second);
        assertThat(row.get("actor")).as("后台动作没有可信身份，只能记 system").isEqualTo(ActorContext.SYSTEM);
    }

    @Test
    @DisplayName("请求结束后线程上下文必须清空（Servlet 线程复用，否则下个请求会继承上一个用户）")
    void clearsActorAfterRequest() throws Exception {
        String token = login(ADMIN, ADMIN_PASSWORD);
        createDatasource(token, "attr-clear-" + UUID.randomUUID());
        assertThat(ActorContext.current())
                .as("过滤器没在 finally 里清理，就会串到下一条请求/定时任务")
                .isEqualTo(ActorContext.SYSTEM);
    }

    @Test
    @DisplayName("actor 不可由请求头伪造（只认服务端会话）")
    void actorCannotBeSpoofedByHeader() throws Exception {
        String token = login(ADMIN, ADMIN_PASSWORD);
        Map<String, Object> payload = datasourcePayload("attr-spoof-" + UUID.randomUUID());
        MvcResult result = mockMvc.perform(post("/api/v1/datasources")
                        .header("Authorization", "Bearer " + token)
                        .header("X-Actor", "mallory")
                        .header("X-Forwarded-User", "mallory")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isCreated())
                .andReturn();
        String id = objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asText();
        assertThat(latestAudit("DATASOURCE_CREATE", id).get("actor")).isEqualTo(ADMIN);
    }

    @Test
    @DisplayName("保留字不能注册成用户名，否则审计归属可被冒充")
    void rejectsReservedUsernames() throws Exception {
        String token = login(ADMIN, ADMIN_PASSWORD);
        for (String reserved : List.of("system", "anonymous", "SYSTEM", "AnOnYmOuS")) {
            mockMvc.perform(post("/api/v1/auth/users")
                            .header("Authorization", "Bearer " + token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "username", reserved,
                                    "password", "Operator-Pass-9",
                                    "role", "OPERATOR"))))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.message").value(
                            org.hamcrest.Matchers.containsString("保留字")));
        }
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM sync_user WHERE lower(username) IN ('system','anonymous')",
                Integer.class)).isZero();
    }

    @Test
    @DisplayName("任务创建/修改/删除都留审计，且归属真实用户（原来一条都没有）")
    void taskCrudIsAuditedWithRealActor() throws Exception {
        String adminToken = login(ADMIN, ADMIN_PASSWORD);
        String frank = "frank-" + UUID.randomUUID().toString().substring(0, 8);
        createUser(adminToken, frank, "Operator-Pass-9", "OPERATOR");
        String token = login(frank, "Operator-Pass-9");

        String taskId = createTask(token, "attr-crud-" + UUID.randomUUID());
        assertThat(latestAudit("TASK_CREATE", taskId).get("actor")).isEqualTo(frank);

        mockMvc.perform(put("/api/v1/tasks/{id}", taskId)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(taskPayload(
                                token, "attr-crud-renamed-" + UUID.randomUUID()))))
                .andExpect(status().isOk());
        assertThat(latestAudit("TASK_UPDATE", taskId).get("actor")).isEqualTo(frank);

        mockMvc.perform(delete("/api/v1/tasks/{id}", taskId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());
        Map<String, Object> deleted = latestAudit("TASK_DELETE", taskId);
        assertThat(deleted.get("actor")).isEqualTo(frank);
        assertThat(String.valueOf(deleted.get("detail")))
                .as("任务行已删除，审计里必须留下可读的任务名")
                .contains("name=");
    }

    // ------------------------------------------------------------------ 工具

    private String login(String username, String password) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("username", username, "password", password))))
                .andReturn();
        String body = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).as("登录失败: %s", body).isEqualTo(200);
        return objectMapper.readTree(body).path("data").path("token").asText();
    }

    private void createUser(String adminToken, String username, String password, String role)
            throws Exception {
        mockMvc.perform(post("/api/v1/auth/users")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", username, "password", password, "role", role))))
                .andExpect(status().isCreated());
    }

    private Map<String, Object> latestAudit(String action, String objectId) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT actor, action, result, detail FROM sync_audit_log"
                        + " WHERE action = ? AND object_id = ? ORDER BY id DESC LIMIT 1",
                action, objectId);
        assertThat(rows).as("应当留下 %s 审计记录", action).isNotEmpty();
        return rows.get(0);
    }

    @Test
    @DisplayName("登出审计归属到登出的人（撤销前必须先取到会话身份）")
    void logoutIsAttributedToTheUser() throws Exception {
        String erin = "erin-" + UUID.randomUUID().toString().substring(0, 8);
        createUser(login(ADMIN, ADMIN_PASSWORD), erin, "Operator-Pass-9", "VIEWER");
        String token = login(erin, "Operator-Pass-9");

        mockMvc.perform(post("/api/v1/auth/logout")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());

        String userId = jdbcTemplate.queryForObject(
                "SELECT id FROM sync_user WHERE username = ?", String.class, erin);
        assertThat(latestAudit("LOGOUT", userId).get("actor")).isEqualTo(erin);
    }

    private String createDatasource(String token, String name) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/datasources")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(datasourcePayload(name))))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asText();
    }

    private Map<String, Object> datasourcePayload(String name) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("type", "MYSQL");
        payload.put("host", "127.0.0.1");
        payload.put("port", 3306);
        payload.put("database", "demo");
        payload.put("username", "reader");
        payload.put("password", "Q#Mysql-1");
        return payload;
    }

    private String createTask(String token, String name) throws Exception {
        Map<String, Object> payload = taskPayload(token, name);
        MvcResult result = mockMvc.perform(post("/api/v1/tasks")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andReturn();
        String body = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).as("创建任务失败: %s", body).isEqualTo(201);
        return objectMapper.readTree(body).path("data").path("id").asText();
    }

    private Map<String, Object> taskPayload(String token, String name) throws Exception {
        String sourceId = createDatasource(token, "src-" + UUID.randomUUID());
        String sinkId = createDorisDatasource(token);

        Map<String, Object> table = new LinkedHashMap<>();
        table.put("sourceTable", "demo.orders");
        table.put("sinkTable", "ods.orders");
        table.put("columns", List.of(Map.of("sourceColumn", "id", "sinkColumn", "id")));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("sourceDatasourceId", sourceId);
        payload.put("sinkDatasourceId", sinkId);
        payload.put("parallelism", 1);
        payload.put("serverId", nextServerId());
        payload.put("sharedTableWriteAcknowledged", true);
        payload.put("tables", List.of(table));
        return payload;
    }

    private String createDorisDatasource(String token) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", "doris-" + UUID.randomUUID());
        payload.put("type", "DORIS");
        payload.put("host", "127.0.0.1");
        payload.put("port", 9030);
        payload.put("httpPort", 8030);
        payload.put("database", "ods");
        payload.put("username", "reader");
        payload.put("password", "Q#Doris-1");
        MvcResult result = mockMvc.perform(post("/api/v1/datasources")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asText();
    }

    private static final AtomicInteger SERVER_ID_SEQ = new AtomicInteger(31000);

    private static String nextServerId() {
        return String.valueOf(SERVER_ID_SEQ.incrementAndGet());
    }
}
