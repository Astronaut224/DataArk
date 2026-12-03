package com.dataark.server.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dataark.server.common.audit.DeniedAccessRecorder;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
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

/**
 * 越权拒绝留痕验收（B42，ADR-0025）。
 *
 * <p>这个功能同时要满足两个相反的要求，所以两侧都要测：
 * <ol>
 *   <li><b>必须留痕</b>：403 之后审计里能查到「谁、对哪个接口、多少次」；</li>
 *   <li><b>不能被刷爆</b>：连打 100 次不能产生 100 条记录，否则一次越权扫描
 *       就能把审计表冲垮，反过来埋葬真正的证据。</li>
 * </ol>
 *
 * <p>另外还守着几条底线：不记录 401（没有可信身份）、不记录正常请求、
 * detail 里不能出现 token 或密码、query string 不进审计。
 */
@SpringBootTest(properties = {
        "dataark.security.auth-disabled=false",
        "dataark.security.admin-username=admin",
        "dataark.security.admin-password=Test-Admin-Pass-1"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DeniedAccessAuditTest {

    private static final String ADMIN = "admin";
    private static final String PASSWORD = "Test-Admin-Pass-1";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private DeniedAccessRecorder recorder;

    @BeforeEach
    void clearAudit() {
        jdbcTemplate.update("DELETE FROM sync_audit_log");
    }

    @Test
    @DisplayName("VIEWER 执行写操作被拒：403 响应不变，且审计留下 ACCESS_DENIED")
    void recordsForbiddenWithActor() throws Exception {
        String adminToken = login(ADMIN, PASSWORD);
        String viewer = newUser(adminToken, "VIEWER");
        String viewerToken = login(viewer, "Operator-Pass-1");

        mockMvc.perform(delete("/api/v1/datasources/ds_whatever")
                        .header("Authorization", "Bearer " + viewerToken))
                .andExpect(status().isForbidden());
        recorder.flushNow();

        List<Map<String, Object>> rows = deniedRows();
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).get("actor")).isEqualTo(viewer);
        assertThat(rows.get(0).get("action")).isEqualTo(DeniedAccessRecorder.ACTION);
        assertThat(rows.get(0).get("object_type")).isEqualTo("endpoint");
        assertThat(rows.get(0).get("object_id")).isEqualTo("DELETE /api/v1/datasources/ds_whatever");
        assertThat(rows.get(0).get("result")).isEqualTo("FAILED");
        // 过滤器层能给出更细的原因：只读角色不能写
        assertThat((String) rows.get(0).get("detail")).contains("reason=ROLE_READ_ONLY");
    }

    @Test
    @DisplayName("连打 100 次只落 1 行，次数累计到 detail（限流采样的核心）")
    void aggregatesRepeatedAttempts() throws Exception {
        String adminToken = login(ADMIN, PASSWORD);
        String viewer = newUser(adminToken, "VIEWER");
        String viewerToken = login(viewer, "Operator-Pass-1");

        for (int i = 0; i < 100; i++) {
            mockMvc.perform(post("/api/v1/tasks")
                            .header("Authorization", "Bearer " + viewerToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{}"))
                    .andExpect(status().isForbidden());
        }
        recorder.flushNow();

        List<Map<String, Object>> rows = deniedRows();
        assertThat(rows).as("100 次越权只应有 1 条审计（否则审计表会被冲垮）").hasSize(1);
        assertThat((String) rows.get(0).get("detail"))
                .contains("count=100")
                .contains("windowSec=");
    }

    @Test
    @DisplayName("不同接口分别聚合：两个路径产生两条记录")
    void aggregatesPerEndpoint() throws Exception {
        String adminToken = login(ADMIN, PASSWORD);
        String viewer = newUser(adminToken, "VIEWER");
        String viewerToken = login(viewer, "Operator-Pass-1");

        mockMvc.perform(post("/api/v1/tasks").header("Authorization", "Bearer " + viewerToken))
                .andExpect(status().isForbidden());
        mockMvc.perform(delete("/api/v1/tasks/task_1").header("Authorization", "Bearer " + viewerToken))
                .andExpect(status().isForbidden());
        recorder.flushNow();

        assertThat(deniedRows()).hasSize(2);
    }

    @Test
    @DisplayName("控制器层抛出的 403 同样被记录（ADMIN 专属接口，OPERATOR 访问）")
    void recordsControllerLevelForbidden() throws Exception {
        String adminToken = login(ADMIN, PASSWORD);
        String operator = newUser(adminToken, "OPERATOR");
        String operatorToken = login(operator, "Operator-Pass-1");

        // 用户管理是 ADMIN 专属，控制器里抛 ApiException.forbidden
        mockMvc.perform(get("/api/v1/auth/users").header("Authorization", "Bearer " + operatorToken))
                .andExpect(status().isForbidden());
        recorder.flushNow();

        List<Map<String, Object>> rows = deniedRows();
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).get("object_id")).isEqualTo("GET /api/v1/auth/users");
        assertThat((String) rows.get(0).get("detail")).contains("reason=FORBIDDEN");
    }

    @Test
    @DisplayName("正常请求与 401 都不产生越权记录")
    void ignoresSuccessAndUnauthorized() throws Exception {
        String adminToken = login(ADMIN, PASSWORD);
        // 正常 200
        mockMvc.perform(get("/api/v1/tasks").header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk());
        // 未登录 → 401（没有可信身份，不该记）
        mockMvc.perform(get("/api/v1/tasks")).andExpect(status().isUnauthorized());
        // 伪造 token → 401
        mockMvc.perform(get("/api/v1/tasks").header("Authorization", "Bearer forged-token"))
                .andExpect(status().isUnauthorized());
        recorder.flushNow();

        assertThat(deniedRows()).isEmpty();
    }

    @Test
    @DisplayName("不记录 query string、token 或密码（审计不能变成新的泄露面）")
    void doesNotLeakSensitiveData() throws Exception {
        String adminToken = login(ADMIN, PASSWORD);
        String viewer = newUser(adminToken, "VIEWER");
        String viewerToken = login(viewer, "Operator-Pass-1");

        mockMvc.perform(post("/api/v1/tasks")
                        .queryParam("password", "Super-Secret-1")
                        .queryParam("token", viewerToken)
                        .header("Authorization", "Bearer " + viewerToken))
                .andExpect(status().isForbidden());
        recorder.flushNow();

        List<Map<String, Object>> rows = deniedRows();
        assertThat(rows).hasSize(1);
        String objectId = (String) rows.get(0).get("object_id");
        String detail = (String) rows.get(0).get("detail");
        assertThat(objectId).isEqualTo("POST /api/v1/tasks");
        assertThat(objectId).doesNotContain("password").doesNotContain("Super-Secret-1");
        assertThat(detail).doesNotContain("Super-Secret-1").doesNotContain(viewerToken);
    }

    // ------------------------------------------------------------------ 工具

    private List<Map<String, Object>> deniedRows() {
        return jdbcTemplate.queryForList(
                "SELECT actor, action, object_type, object_id, result, detail FROM sync_audit_log"
                        + " WHERE action = ? ORDER BY id", DeniedAccessRecorder.ACTION);
    }

    private String newUser(String adminToken, String role) throws Exception {
        String username = role.toLowerCase() + "-" + UUID.randomUUID().toString().substring(0, 8);
        mockMvc.perform(post("/api/v1/auth/users")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", username, "password", "Operator-Pass-1", "role", role))))
                .andExpect(status().isCreated());
        return username;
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
}
