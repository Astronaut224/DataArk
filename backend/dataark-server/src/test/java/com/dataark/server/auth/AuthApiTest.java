package com.dataark.server.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dataark.server.common.api.ApiResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.Map;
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
 * 登录鉴权验收（B12）。
 *
 * <p>这里**显式开启鉴权**（其它接口测试通过 {@code auth-disabled=true} 关闭），
 * 因此本类是「鉴权真的生效」的唯一证据，必须覆盖：
 * 未登录拦截、登录成功/失败、账号枚举防护、失败锁定、登出失效、角色授权、哈希不外泄。
 */
@SpringBootTest(properties = {
        "dataark.security.auth-disabled=false",
        "dataark.security.admin-username=admin",
        "dataark.security.admin-password=Test-Admin-Pass-1"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AuthApiTest {

    private static final String ADMIN = "admin";
    private static final String PASSWORD = "Test-Admin-Pass-1";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private SessionStore sessionStore;

    private String login(String username, String password) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("username", username, "password", password))))
                .andReturn();
        if (result.getResponse().getStatus() != 200) {
            throw new IllegalStateException("登录失败：" + result.getResponse().getContentAsString());
        }
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("token").asText();
    }

    @Test
    @DisplayName("未登录访问受保护接口：401 + 可读提示（不是 500、不是空响应）")
    void blocksAnonymousAccess() throws Exception {
        mockMvc.perform(get("/api/v1/datasources"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("未登录")));
    }

    @Test
    @DisplayName("健康检查与登录本身不需要登录（否则没法登录）")
    void keepsHealthAndLoginPublic() throws Exception {
        mockMvc.perform(get("/api/v1/health")).andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("username", ADMIN, "password", PASSWORD))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.token").isNotEmpty())
                .andExpect(jsonPath("$.data.user.role").value("ADMIN"));
    }

    @Test
    @DisplayName("登录后带 token 可访问；响应里绝不出现密码哈希")
    void tokenGrantsAccessWithoutLeakingHash() throws Exception {
        String token = login(ADMIN, PASSWORD);

        MvcResult me = mockMvc.perform(get("/api/v1/auth/me")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.username").value(ADMIN))
                .andReturn();
        assertThat(me.getResponse().getContentAsString()).doesNotContain("$2a$");
        assertThat(me.getResponse().getContentAsString()).doesNotContain("passwordHash");

        mockMvc.perform(get("/api/v1/datasources").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("账号枚举防护：用户不存在与密码错误返回同一条文案")
    void doesNotRevealWhetherUserExists() throws Exception {
        MvcResult wrongUser = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("username", "no-such-user", "password", "whatever-123"))))
                .andExpect(status().isUnauthorized())
                .andReturn();
        String messageForUnknown = objectMapper.readTree(
                wrongUser.getResponse().getContentAsString()).path("message").asText();

        MvcResult wrongPassword = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("username", ADMIN, "password", "wrong-password-123"))))
                .andExpect(status().isUnauthorized())
                .andReturn();
        String messageForBadPassword = objectMapper.readTree(
                wrongPassword.getResponse().getContentAsString()).path("message").asText();

        assertThat(messageForUnknown).isEqualTo(messageForBadPassword);
        assertThat(messageForUnknown).isEqualTo("用户名或密码不正确");
    }

    @Test
    @DisplayName("登出后 token 立即失效（服务端撤销，不是客户端删一删）")
    void logoutRevokesToken() throws Exception {
        String token = login(ADMIN, PASSWORD);
        mockMvc.perform(post("/api/v1/auth/logout").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("伪造/过期 token 一律 401")
    void rejectsBogusTokens() throws Exception {
        mockMvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer not-a-real-token"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/auth/me").header("Authorization", "Basic abc"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("VIEWER 只读：读接口可以，写接口 403")
    void viewerCannotWrite() throws Exception {
        String adminToken = login(ADMIN, PASSWORD);
        mockMvc.perform(post("/api/v1/auth/users")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", "viewer-" + System.nanoTime(),
                                "password", "Viewer-Pass-123",
                                "role", "VIEWER"))))
                .andExpect(status().isCreated());

        String viewerName = jdbcTemplate.queryForObject(
                "SELECT username FROM sync_user WHERE role = 'VIEWER' ORDER BY created_at DESC LIMIT 1",
                String.class);
        String viewerToken = login(viewerName, "Viewer-Pass-123");

        mockMvc.perform(get("/api/v1/tasks").header("Authorization", "Bearer " + viewerToken))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/v1/datasources")
                        .header("Authorization", "Bearer " + viewerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "name", "should-fail", "type", "MYSQL", "host", "127.0.0.1",
                                "port", 3306, "username", "u", "password", "p1"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    @Test
    @DisplayName("非 ADMIN 不能管理用户（403）")
    void operatorCannotManageUsers() throws Exception {
        String adminToken = login(ADMIN, PASSWORD);
        String name = "operator-" + System.nanoTime();
        mockMvc.perform(post("/api/v1/auth/users")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", name, "password", "Operator-Pass-1", "role", "OPERATOR"))))
                .andExpect(status().isCreated());

        String token = login(name, "Operator-Pass-1");
        mockMvc.perform(get("/api/v1/auth/users").header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("数据库只存 BCrypt 哈希，不存明文密码")
    void storesHashNotPlaintext() throws Exception {
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT password_hash FROM sync_user WHERE username = ?", ADMIN);
        String hash = String.valueOf(row.get("password_hash"));
        assertThat(hash).startsWith("$2");
        assertThat(hash).doesNotContain(PASSWORD);
    }

    @Test
    @DisplayName("连续失败达阈值后锁定：即使密码正确也拒绝（并说明还需等待多久）")
    void locksAccountAfterTooManyFailures() throws Exception {
        String adminToken = login(ADMIN, PASSWORD);
        String name = "lock-" + System.nanoTime();
        mockMvc.perform(post("/api/v1/auth/users")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", name, "password", "Lock-Test-Pass-1", "role", "VIEWER"))))
                .andExpect(status().isCreated());

        for (int i = 0; i < AuthService.MAX_FAILED_ATTEMPTS; i++) {
            mockMvc.perform(post("/api/v1/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    Map.of("username", name, "password", "definitely-wrong"))))
                    .andExpect(status().isUnauthorized());
        }

        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("username", name, "password", "Lock-Test-Pass-1"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("锁定")));
    }

    @Test
    @DisplayName("改密码后该用户所有会话失效（含当前），必须重新登录")
    void changePasswordRevokesSessions() throws Exception {
        String adminToken = login(ADMIN, PASSWORD);
        String name = "chpwd-" + System.nanoTime();
        mockMvc.perform(post("/api/v1/auth/users")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", name, "password", "Change-Me-123", "role", "VIEWER"))))
                .andExpect(status().isCreated());
        String token = login(name, "Change-Me-123");

        mockMvc.perform(post("/api/v1/auth/password")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "oldPassword", "Change-Me-123", "newPassword", "New-Pass-4567"))))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isUnauthorized());
        assertThat(login(name, "New-Pass-4567")).isNotBlank();
    }

    @Test
    @DisplayName("弱密码被拒绝（长度 + 常见片段）")
    void rejectsWeakPasswords() throws Exception {
        String token = login(ADMIN, PASSWORD);
        for (String weak : new String[] {"short", "password123", "dataark-2026"}) {
            mockMvc.perform(post("/api/v1/auth/users")
                            .header("Authorization", "Bearer " + token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "username", "weak-" + System.nanoTime(),
                                    "password", weak, "role", "VIEWER"))))
                    .andExpect(status().isBadRequest());
        }
    }

    @Test
    @DisplayName("会话表不落库：登录只在内存里增加会话")
    void sessionsAreInMemoryOnly() throws Exception {
        // 不能断言「总数变大」：单用户并发会话有上限（MAX_SESSIONS_PER_USER），
        // 本上下文里前面的用例可能已经把该用户填满，登录会淘汰旧会话、总数不变。
        // 这里断言「刚拿到的 token 能解析出会话」，与用例本意一致且与执行顺序无关。
        String token = login(ADMIN, PASSWORD);
        assertThat(sessionStore.resolve(token)).isPresent();
        // 没有任何会话表
        Integer tables = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name LIKE '%session%'",
                Integer.class);
        assertThat(tables).isZero();
    }

    /* ==================== 用户管理（P0b） ==================== */

    @Test
    @DisplayName("新建账号默认：来源 password、不允许统一登录、响应带新字段")
    void createdUserDefaultsToPasswordSourceAndNotSsoAllowed() throws Exception {
        String token = login(ADMIN, PASSWORD);
        String username = "mgmt-default-" + System.nanoTime();

        MvcResult result = mockMvc.perform(post("/api/v1/auth/users")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", username,
                                "displayName", "默认用户",
                                "password", "Default-Pass-9",
                                "role", "VIEWER"))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.source").value("password"))
                .andExpect(jsonPath("$.data.ssoLoginAllowed").value(false))
                .andReturn();
        // 用户管理页要靠 id 做行内操作
        assertThat(objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asText()).isNotBlank();
    }

    @Test
    @DisplayName("改角色：200 + 审计；改放行标记也留痕")
    void updateUserRoleAndSsoAllowance() throws Exception {
        String token = login(ADMIN, PASSWORD);
        String id = createUser(token, "mgmt-role-" + System.nanoTime(), "OPERATOR");

        mockMvc.perform(patch("/api/v1/auth/users/" + id)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"VIEWER\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.role").value("VIEWER"));

        mockMvc.perform(patch("/api/v1/auth/users/" + id)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ssoLoginAllowed\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ssoLoginAllowed").value(true));

        assertThat(countAudit("USER_ROLE_CHANGED")).isGreaterThanOrEqualTo(1);
        assertThat(countAudit("SSO_LOGIN_ALLOWED_CHANGED")).isGreaterThanOrEqualTo(1);
    }

    @Test
    @DisplayName("停用账号：已有会话**立即**失效（不是等 TTL）")
    void disablingUserRevokesSessionsImmediately() throws Exception {
        String adminToken = login(ADMIN, PASSWORD);
        String username = "mgmt-disable-" + System.nanoTime();
        String id = createUser(adminToken, username, "OPERATOR");
        String victimToken = login(username, "Default-Pass-1");

        mockMvc.perform(get("/api/v1/datasources").header("Authorization", "Bearer " + victimToken))
                .andExpect(status().isOk());

        mockMvc.perform(patch("/api/v1/auth/users/" + id)
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(false));

        mockMvc.perform(get("/api/v1/datasources").header("Authorization", "Bearer " + victimToken))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("重置密码：旧会话失效、新密码可登录、弱密码拒绝")
    void resetPasswordRevokesSessionsAndValidatesStrength() throws Exception {
        String adminToken = login(ADMIN, PASSWORD);
        String username = "mgmt-reset-" + System.nanoTime();
        String id = createUser(adminToken, username, "VIEWER");
        String victimToken = login(username, "Default-Pass-1");

        // 弱密码必须拒绝（与"改自己密码"同一套强度规则）
        mockMvc.perform(post("/api/v1/auth/users/" + id + "/password")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"newPassword\":\"12345678\"}"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/v1/auth/users/" + id + "/password")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"newPassword\":\"Reset-Pass-2026\"}"))
                .andExpect(status().isOk());

        // 旧会话被踢
        mockMvc.perform(get("/api/v1/datasources").header("Authorization", "Bearer " + victimToken))
                .andExpect(status().isUnauthorized());
        // 新密码可用
        assertThat(login(username, "Reset-Pass-2026")).isNotBlank();
        assertThat(countAudit("USER_PASSWORD_RESET")).isGreaterThanOrEqualTo(1);
    }

    @Test
    @DisplayName("护栏：最后一个可用管理员不能被停用/降级（用例内自我还原状态）")
    void lastAdminCannotBeDisabledOrDemoted() throws Exception {
        String adminToken = login(ADMIN, PASSWORD);
        String secondAdminName = "mgmt-admin2-" + System.nanoTime();
        String secondAdminId = createAdmin(adminToken, secondAdminName);

        // ① 有另一位管理员时，可以停用（不是"永远不能动管理员"）
        mockMvc.perform(patch("/api/v1/auth/users/" + secondAdminId)
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":false}"))
                .andExpect(status().isOk());
        mockMvc.perform(patch("/api/v1/auth/users/" + secondAdminId)
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true}"))
                .andExpect(status().isOk());

        String secondAdminToken = login(secondAdminName, "Default-Pass-1");
        String adminId = jdbcTemplate.queryForObject(
                "SELECT id FROM sync_user WHERE username = ?", String.class, ADMIN);

        // ② 停用唯一的管理员（admin）→ 允许，此时第二个管理员成为"最后一个"
        mockMvc.perform(patch("/api/v1/auth/users/" + adminId)
                        .header("Authorization", "Bearer " + secondAdminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":false}"))
                .andExpect(status().isOk());

        // ③ 现在第二个管理员是最后一个可用 ADMIN：停用/降级都必须 409
        mockMvc.perform(patch("/api/v1/auth/users/" + secondAdminId)
                        .header("Authorization", "Bearer " + secondAdminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":false}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("LAST_ADMIN_PROTECTED"));

        mockMvc.perform(patch("/api/v1/auth/users/" + secondAdminId)
                        .header("Authorization", "Bearer " + secondAdminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"VIEWER\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("LAST_ADMIN_PROTECTED"));

        // ④ 还原：把 admin 恢复可用，否则后续用例登不进来（这条很关键，别删）
        mockMvc.perform(patch("/api/v1/auth/users/" + adminId)
                        .header("Authorization", "Bearer " + secondAdminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true}"))
                .andExpect(status().isOk());
        assertThat(login(ADMIN, PASSWORD)).isNotBlank();
    }

    @Test
    @DisplayName("授权边界：OPERATOR/VIEWER 不能管理用户")
    void nonAdminCannotManageUsers() throws Exception {
        String adminToken = login(ADMIN, PASSWORD);
        String operatorName = "mgmt-op-" + System.nanoTime();
        String operatorId = createUser(adminToken, operatorName, "OPERATOR");
        String operatorToken = login(operatorName, "Default-Pass-1");

        // 改别人 / 改自己 / 重置密码，三条都要 403
        mockMvc.perform(patch("/api/v1/auth/users/" + operatorId)
                        .header("Authorization", "Bearer " + operatorToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"ADMIN\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/auth/users/" + operatorId + "/password")
                        .header("Authorization", "Bearer " + operatorToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"newPassword\":\"Hacked-Pass-9\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/auth/users").header("Authorization", "Bearer " + operatorToken))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("用户不存在：404 USER_NOT_FOUND（而不是 500）")
    void unknownUserIsNotFound() throws Exception {
        String token = login(ADMIN, PASSWORD);
        mockMvc.perform(patch("/api/v1/auth/users/usr_does_not_exist")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"VIEWER\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("USER_NOT_FOUND"));
    }

    private String createUser(String adminToken, String username, String role) throws Exception {
        MvcResult created = mockMvc.perform(post("/api/v1/auth/users")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", username,
                                "displayName", username,
                                "password", "Default-Pass-1",
                                "role", role))))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("id").asText();
    }

    private String createAdmin(String adminToken, String username) throws Exception {
        return createUser(adminToken, username, "ADMIN");
    }

    private int countAudit(String action) {
        Integer n = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM sync_audit_log WHERE action = ?", Integer.class, action);
        return n == null ? 0 : n;
    }
}
