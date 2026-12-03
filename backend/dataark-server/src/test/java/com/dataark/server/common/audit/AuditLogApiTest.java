package com.dataark.server.common.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * 审计查询验收（B11）。
 *
 * <p>审计是「事后追责」的唯一依据，所以查询本身也要被验证：
 * <ol>
 *   <li><b>过滤真的过滤</b>：动作/操作者/对象/结果/时间/关键字都能命中与排除；</li>
 *   <li><b>分页不重不漏</b>：翻页并集等于全量，{@code total} 与筛选一致；</li>
 *   <li><b>非法输入报错而不是静默忽略</b>：审计查询「悄悄少给/多给」比报错危险；</li>
 *   <li><b>权限</b>：仅 ADMIN；匿名 401、只读/操作员 403；</li>
 *   <li><b>时间戳宽度固定</b>：范围过滤靠字符串比较，格式一旦变宽就会排错序。</li>
 * </ol>
 *
 * <p>写法说明：所有断言都在**登录之后**清空审计表再自行造数 ——
 * 登录本身会写 {@code LOGIN_SUCCESS}，否则「总共几条」永远比预期多一条。
 * 查询参数一律用 {@code .param(...)} 传，避免把 {@code %}、{@code :} 直接拼进 URL 被二次编码。
 */
@SpringBootTest(properties = {
        "dataark.security.auth-disabled=false",
        "dataark.security.admin-username=admin",
        "dataark.security.admin-password=Test-Admin-Pass-1"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AuditLogApiTest {

    private static final String ADMIN = "admin";
    private static final String PASSWORD = "Test-Admin-Pass-1";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private String marker;

    private String newMarker() {
        marker = "t" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        return marker;
    }

    @Test
    @DisplayName("ADMIN 可查询：返回分页结构，total 与筛选条件一致")
    void adminCanQueryPagedResult() throws Exception {
        String token = login(ADMIN, PASSWORD);
        newMarker();
        clearAudit();
        seed("DATASOURCE_CREATE", "datasource", marker + "-a", AuditLogRepository.SUCCESS, "name=alpha", Instant.now());
        seed("TASK_CREATE", "task", marker + "-b", AuditLogRepository.SUCCESS, "name=beta", Instant.now());

        JsonNode page = query(token);
        assertThat(page.path("page").asInt()).isEqualTo(1);
        assertThat(page.path("size").asInt()).isEqualTo(AuditLogFilter.DEFAULT_SIZE);
        assertThat(page.path("total").asLong()).isEqualTo(2);
        assertThat(page.path("items")).hasSize(2);
        // 字段齐全：前端表格直接绑这些键
        JsonNode first = page.path("items").get(0);
        assertThat(first.hasNonNull("id")).isTrue();
        assertThat(first.path("actor").asText()).isEqualTo(ADMIN);
        assertThat(first.path("createdAt").asText()).endsWith("Z");
    }

    @Test
    @DisplayName("按动作/对象/结果过滤：命中与排除都要成立")
    void filtersByActionObjectAndResult() throws Exception {
        String token = login(ADMIN, PASSWORD);
        newMarker();
        clearAudit();
        seed("DATASOURCE_CREATE", "datasource", marker + "-1", AuditLogRepository.SUCCESS, "name=x", Instant.now());
        seed("TASK_CREATE", "task", marker + "-2", AuditLogRepository.SUCCESS, "name=y", Instant.now());
        seed("LOGIN_FAILED", "user", marker + "-3", AuditLogRepository.FAILED, "reason=BAD_PASSWORD", Instant.now());

        assertTotal(token, Map.of("action", "TASK_CREATE"), 1);
        assertTotal(token, Map.of("objectType", "datasource"), 1);
        assertTotal(token, Map.of("objectId", marker + "-3"), 1);
        assertTotal(token, Map.of("result", "FAILED"), 1);
        assertTotal(token, Map.of("result", "SUCCESS"), 2);
        // 多条件是与关系
        assertTotal(token, Map.of("action", "TASK_CREATE", "result", "FAILED"), 0);
        // 空串等于不筛选（前端清空输入框后不必特殊处理）
        assertTotal(token, Map.of("action", "", "result", ""), 3);
    }

    @Test
    @DisplayName("按时间范围过滤：闭区间，边界行会被包含")
    void filtersByTimeRange() throws Exception {
        String token = login(ADMIN, PASSWORD);
        newMarker();
        clearAudit();
        Instant base = Instant.parse("2026-11-01T00:00:00Z");
        seed("A_EARLY", "task", marker + "-e", AuditLogRepository.SUCCESS, "d=1", base.minus(2, ChronoUnit.HOURS));
        seed("A_BOUNDARY", "task", marker + "-b", AuditLogRepository.SUCCESS, "d=2", base);
        seed("A_LATE", "task", marker + "-l", AuditLogRepository.SUCCESS, "d=3", base.plus(2, ChronoUnit.HOURS));

        assertThat(actionsOf(query(token, Map.of("from", base.toString()))))
                .containsExactly("A_LATE", "A_BOUNDARY");
        assertThat(actionsOf(query(token, Map.of("to", base.toString()))))
                .containsExactly("A_BOUNDARY", "A_EARLY");
        // 两端都给：只有边界那一刻
        assertThat(actionsOf(query(token, Map.of("from", base.toString(), "to", base.toString()))))
                .containsExactly("A_BOUNDARY");
    }

    @Test
    @DisplayName("关键字只对 detail 做子串匹配，通配符按字面量处理")
    void keywordMatchesDetailLiterally() throws Exception {
        String token = login(ADMIN, PASSWORD);
        newMarker();
        clearAudit();
        seed("TASK_UPDATE", "task", marker + "-1", AuditLogRepository.SUCCESS, "name=percent%name", Instant.now());
        seed("TASK_UPDATE", "task", marker + "-2", AuditLogRepository.SUCCESS, "name=plain", Instant.now());
        seed("TASK_UPDATE", "task", marker + "-3", AuditLogRepository.SUCCESS, "name=a_b", Instant.now());

        assertTotal(token, Map.of("keyword", "plain"), 1);
        // '%' 未转义会匹配所有行，等于筛选失效
        assertTotal(token, Map.of("keyword", "percent%name"), 1);
        assertTotal(token, Map.of("keyword", "%"), 1);
        // '_' 未转义会匹配任意单字符（"a_b" 会命中 "axb" 之类）
        assertTotal(token, Map.of("keyword", "a_b"), 1);
    }

    @Test
    @DisplayName("按操作者过滤：只返回该用户自己的记录")
    void filtersByActor() throws Exception {
        String adminToken = login(ADMIN, PASSWORD);
        String operator = "op-" + UUID.randomUUID().toString().substring(0, 8);
        createUser(adminToken, operator, "Operator-Pass-1", "OPERATOR");
        String operatorToken = login(operator, "Operator-Pass-1");
        newMarker();
        clearAudit();

        createDatasource(adminToken, marker + "-by-admin");
        createDatasource(operatorToken, marker + "-by-operator");

        JsonNode adminPage = query(adminToken, Map.of("action", "DATASOURCE_CREATE", "actor", ADMIN));
        assertThat(adminPage.path("total").asLong()).isEqualTo(1);
        assertThat(actorsOf(adminPage)).containsOnly(ADMIN);

        JsonNode operatorPage = query(adminToken, Map.of("action", "DATASOURCE_CREATE", "actor", operator));
        assertThat(operatorPage.path("total").asLong()).isEqualTo(1);
        assertThat(actorsOf(operatorPage)).containsOnly(operator);
    }

    @Test
    @DisplayName("分页不重不漏：翻页并集等于全量，且按时间倒序")
    void paginatesWithoutGapsOrDuplicates() throws Exception {
        String token = login(ADMIN, PASSWORD);
        newMarker();
        clearAudit();
        Instant base = Instant.parse("2026-11-10T00:00:00Z");
        for (int i = 0; i < 7; i++) {
            seed("PAGE_TEST", "task", marker + "-p" + i, AuditLogRepository.SUCCESS,
                    "seq=" + i, base.plus(i, ChronoUnit.MINUTES));
        }

        List<String> firstPage = objectIdsOf(query(token, Map.of("action", "PAGE_TEST", "page", "1", "size", "3")));
        List<String> secondPage = objectIdsOf(query(token, Map.of("action", "PAGE_TEST", "page", "2", "size", "3")));
        List<String> thirdPage = objectIdsOf(query(token, Map.of("action", "PAGE_TEST", "page", "3", "size", "3")));

        assertThat(firstPage).hasSize(3);
        assertThat(secondPage).hasSize(3);
        assertThat(thirdPage).hasSize(1);
        assertThat(firstPage).doesNotContainAnyElementsOf(secondPage);

        List<String> paged = new ArrayList<>();
        paged.addAll(firstPage);
        paged.addAll(secondPage);
        paged.addAll(thirdPage);
        List<String> all = jdbcTemplate.queryForList(
                "SELECT object_id FROM sync_audit_log WHERE action = 'PAGE_TEST'"
                        + " ORDER BY created_at DESC, id DESC", String.class);
        assertThat(paged).containsExactlyElementsOf(all);

        // 倒序：第一页第一条应是时间最大的（最后插入的 p6）
        assertThat(firstPage.get(0)).isEqualTo(marker + "-p6");
        // total 与分页无关
        assertThat(query(token, Map.of("action", "PAGE_TEST", "page", "2", "size", "3"))
                .path("total").asLong()).isEqualTo(7);
        // 超出末页：返回空列表但 total 仍然正确（不是 0，也不是报错）
        JsonNode beyond = query(token, Map.of("action", "PAGE_TEST", "page", "9", "size", "3"));
        assertThat(beyond.path("items")).isEmpty();
        assertThat(beyond.path("total").asLong()).isEqualTo(7);
    }

    @Test
    @DisplayName("非法参数返回 400 并说明原因，不静默忽略")
    void rejectsInvalidParameters() throws Exception {
        String token = login(ADMIN, PASSWORD);
        newMarker();
        clearAudit();

        for (Map<String, String> params : List.of(
                Map.of("result", "UNKNOWN"),
                Map.of("from", "not-a-time"),
                Map.of("to", "2026-13-01T00:00:00Z"),
                Map.of("from", "2026-11-02T00:00:00Z", "to", "2026-11-01T00:00:00Z"),
                Map.of("page", "0"),
                Map.of("size", "0"),
                Map.of("size", String.valueOf(AuditLogFilter.MAX_SIZE + 1)),
                // 非数字/小数：由 Spring 的类型转换抛出，必须落成 400 而不是 500
                Map.of("size", "abc"),
                Map.of("page", "1.5"),
                Map.of("keyword", "x".repeat(AuditLogFilter.MAX_KEYWORD + 1)))) {
            mockMvc.perform(request("/api/v1/audit-logs", token, params))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
        }
    }

    @Test
    @DisplayName("权限：匿名 401，OPERATOR / VIEWER 403，仅 ADMIN 可查")
    void onlyAdminCanQuery() throws Exception {
        mockMvc.perform(get("/api/v1/audit-logs")).andExpect(status().isUnauthorized());

        String adminToken = login(ADMIN, PASSWORD);
        for (String role : List.of("OPERATOR", "VIEWER")) {
            String username = role.toLowerCase() + "-" + UUID.randomUUID().toString().substring(0, 8);
            createUser(adminToken, username, "Operator-Pass-1", role);
            String token = login(username, "Operator-Pass-1");
            mockMvc.perform(request("/api/v1/audit-logs", token, Map.of()))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("FORBIDDEN"));
            mockMvc.perform(request("/api/v1/audit-logs/actions", token, Map.of()))
                    .andExpect(status().isForbidden());
        }
    }

    @Test
    @DisplayName("动作清单：返回库里真实出现过的动作（按名排序）")
    void listsDistinctActions() throws Exception {
        String token = login(ADMIN, PASSWORD);
        newMarker();
        clearAudit();
        seed("ZZ_ONE", "task", marker + "-1", AuditLogRepository.SUCCESS, "d=1", Instant.now());
        seed("AA_TWO", "task", marker + "-2", AuditLogRepository.SUCCESS, "d=2", Instant.now());

        MvcResult result = mockMvc.perform(request("/api/v1/audit-logs/actions", token, Map.of()))
                .andExpect(status().isOk())
                .andReturn();
        List<String> actions = new ArrayList<>();
        objectMapper.readTree(result.getResponse().getContentAsString()).path("data")
                .forEach(node -> actions.add(node.asText()));
        assertThat(actions).containsExactly("AA_TWO", "ZZ_ONE");
    }

    @Test
    @DisplayName("写入的时间戳固定 30 位，范围过滤才能靠字符串比较")
    void writesFixedWidthTimestamps() throws Exception {
        String token = login(ADMIN, PASSWORD);
        newMarker();
        clearAudit();
        createDatasource(token, marker + "-ts");

        String createdAt = jdbcTemplate.queryForObject(
                "SELECT created_at FROM sync_audit_log WHERE action = 'DATASOURCE_CREATE'"
                        + " ORDER BY id DESC LIMIT 1", String.class);
        assertThat(createdAt).hasSize(30).endsWith("Z").contains(".");
        // 能被解析回来，且再格式化后与库中完全一致（幂等）
        assertThat(AuditTimestamps.format(Instant.parse(createdAt))).isEqualTo(createdAt);
    }

    // ------------------------------------------------------------------ 工具

    /** 清空审计表：必须在本用例所有登录动作**之后**调用。 */
    private void clearAudit() {
        jdbcTemplate.update("DELETE FROM sync_audit_log");
    }

    private void seed(String action, String objectType, String objectId, String result,
                      String detail, Instant createdAt) {
        jdbcTemplate.update(
                "INSERT INTO sync_audit_log (actor, action, object_type, object_id, result, detail, created_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?)",
                ADMIN, action, objectType, objectId, result, detail, AuditTimestamps.format(createdAt));
    }

    private MockHttpServletRequestBuilder request(String path, String token, Map<String, String> params) {
        MockHttpServletRequestBuilder builder = get(path).header("Authorization", "Bearer " + token);
        params.forEach(builder::param);
        return builder;
    }

    private JsonNode query(String token) throws Exception {
        return query(token, Map.of());
    }

    private JsonNode query(String token, Map<String, String> params) throws Exception {
        MvcResult result = mockMvc.perform(request("/api/v1/audit-logs", token, params))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
    }

    private void assertTotal(String token, Map<String, String> params, int expected) throws Exception {
        assertThat(query(token, params).path("total").asLong())
                .as("查询 %s 的 total", params).isEqualTo(expected);
    }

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

    private void createDatasource(String token, String name) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("type", "MYSQL");
        payload.put("host", "127.0.0.1");
        payload.put("port", 3306);
        payload.put("database", "demo");
        payload.put("username", "reader");
        payload.put("password", "Q#Mysql-1");
        mockMvc.perform(post("/api/v1/datasources")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isCreated());
    }

    private static List<String> textsOf(JsonNode page, String field) {
        List<String> values = new ArrayList<>();
        page.path("items").forEach(item -> values.add(item.path(field).asText()));
        return values;
    }

    private static List<String> actionsOf(JsonNode page) {
        return textsOf(page, "action");
    }

    private static List<String> actorsOf(JsonNode page) {
        return textsOf(page, "actor");
    }

    private static List<String> objectIdsOf(JsonNode page) {
        return textsOf(page, "objectId");
    }
}
