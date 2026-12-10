package com.dataark.server.auth.sso;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 统一登录换票验收（P0）。
 *
 * <p>用**真实 HTTP** 的假身份源（{@link FakeIdp}）而不是 mock 验票客户端：401/502/超时这几条分支
 * 的价值就在真实状态码与真实超时上，mock 掉之后测的就只是"我自己写的 if"。
 *
 * <p>限流参数特意设成「每分钟 1 个 + 突发 50」：每个用例开头 {@code reset()} 回满桶，单个用例最多
 * 消耗两三个令牌；要测 429 的那个用例把 50 个令牌一次抽干即可——不需要为它单起一套 Spring 上下文。
 */
@SpringBootTest(properties = {
        "dataark.security.auth-disabled=false",
        "dataark.security.admin-username=admin",
        "dataark.security.admin-password=Test-Admin-Pass-1",
        "dataark.sso.enabled=true",
        "dataark.sso.auto-provision=true",
        "dataark.sso.rate-limit-burst=50",
        "dataark.sso.rate-limit-per-minute=1",
        "dataark.sso.default-landing-path=/overview"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SsoApiTest {

    private static final String PSK = "test-shared-secret-please-32-chars-min";
    private static final FakeIdp IDP = startIdp();

    private static FakeIdp startIdp() {
        try {
            return FakeIdp.start(PSK);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new UncheckedIOException(new java.io.IOException(e));
        }
    }

    @DynamicPropertySource
    static void ssoProperties(DynamicPropertyRegistry registry) {
        registry.add("dataark.sso.verify-url", IDP::verifyUrl);
        registry.add("dataark.sso.shared-secret", () -> PSK);
    }

    @AfterAll
    static void stopIdp() {
        IDP.close();
    }

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private SsoRateLimiter rateLimiter;
    @Autowired
    private SsoProperties ssoProperties;
    @Autowired
    private ObjectMapper objectMapper;

    @BeforeEach
    void resetState() {
        rateLimiter.reset();
        // 审计与被测账号按用例清空：否则断言会随执行顺序漂移（上一个用例留下的行会被数进来），
        // 这类"顺序相关的假绿/假红"是最难查的一类测试问题。
        jdbcTemplate.update("DELETE FROM sync_audit_log");
        jdbcTemplate.update("DELETE FROM sync_user WHERE username <> 'admin'");
        // 每个用例都从"管理员未放行统一登录"这个出厂状态开始，避免用例之间互相抬高权限
        jdbcTemplate.update("UPDATE sync_user SET sso_login_allowed = 0 WHERE username = 'admin'");
    }

    // ---------- 自动建号 ----------

    @Test
    @DisplayName("未知用户：自动建号只能建 VIEWER，来源 sso，并立即可用")
    void unknownUserIsProvisionedAsViewer() throws Exception {
        MvcResult result = exchange("ok:zhangsan-a1")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.user.username").value("zhangsan-a1"))
                .andExpect(jsonPath("$.data.user.role").value("VIEWER"))
                .andExpect(jsonPath("$.data.user.source").value("sso"))
                .andExpect(jsonPath("$.data.user.ssoLoginAllowed").value(true))
                .andReturn();

        String token = dataNode(result).get("token").asText();
        // 换来的 token 必须和账号密码登录的 token 完全同构：能直接用于后续接口
        mockMvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.username").value("zhangsan-a1"));
        // 只读角色不能写
        mockMvc.perform(post("/api/v1/datasources")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("大小写不同视为同一账号，不重复建号")
    void caseInsensitiveDoesNotDuplicate() throws Exception {
        exchange("ok:CaseUser").andExpect(status().isOk());
        exchange("ok:CASEUSER").andExpect(status().isOk()).andExpect(jsonPath("$.data.user.username").value("caseuser"));
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM sync_user WHERE lower(username) = 'caseuser'", Integer.class);
        assertThat(count).isEqualTo(1);
    }

    @Test
    @DisplayName("审计保留字不能被自动建成账号")
    void reservedUsernameIsRejected() throws Exception {
        exchange("ok:system")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SSO_USERNAME_INVALID"));
        exchange("ok:anonymous")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SSO_USERNAME_INVALID"));
    }

    // ---------- 白名单闸门（本方案的核心） ----------

    @Test
    @DisplayName("本地已有账号但未放行统一登录：403 + 留审计")
    void existingAccountWithoutAllowanceIsRejected() throws Exception {
        exchange("ok:admin")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SSO_LOGIN_NOT_ALLOWED"));

        assertThat(auditCount("SSO_LOGIN_FAILED", "NOT_ALLOWED")).isEqualTo(1);
        assertThat(sessionCount()).isZero();
    }

    @Test
    @DisplayName("身份源给大驼峰 Admin 也不能绕过白名单拿到 ADMIN")
    void uppercaseAdminCannotBypassAllowlist() throws Exception {
        exchange("ok:Admin")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SSO_LOGIN_NOT_ALLOWED"));
    }

    @Test
    @DisplayName("管理员显式放行后，按原角色进入（ADMIN 仍是 ADMIN）")
    void allowedAccountKeepsItsRole() throws Exception {
        jdbcTemplate.update("UPDATE sync_user SET sso_login_allowed = 1 WHERE username = 'admin'");
        exchange("ok:admin")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.user.role").value("ADMIN"))
                .andExpect(jsonPath("$.data.user.source").value("password"));

        assertThat(auditCount("SSO_LOGIN_SUCCESS", "path=existing")).isEqualTo(1);
    }

    @Test
    @DisplayName("已停用账号即使放行也不能进入")
    void disabledAccountIsRejected() throws Exception {
        insertUser("disabled-user", "VIEWER", false, true);
        exchange("ok:disabled-user")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SSO_USER_DISABLED"));
    }

    // ---------- 票据与上游 ----------

    @Test
    @DisplayName("票据无效：401")
    void invalidTicketIsRejected() throws Exception {
        exchange("bad")
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("SSO_TICKET_INVALID"));
    }

    @Test
    @DisplayName("缺票据：400（业务码而不是通用校验码）")
    void missingTicketIsBadRequest() throws Exception {
        mockMvc.perform(post("/api/v1/auth/sso/exchange")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SSO_TICKET_MISSING"));
    }

    @Test
    @DisplayName("上游 500：502")
    void upstreamErrorIsBadGateway() throws Exception {
        exchange("boom")
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("SSO_UPSTREAM_UNAVAILABLE"));
    }

    @Test
    @DisplayName("上游超过 5 秒：我方 502，且总耗时卡在前端 8 秒超时之内")
    void slowUpstreamTimesOut() throws Exception {
        long start = System.nanoTime();
        exchange("slow")
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("SSO_UPSTREAM_UNAVAILABLE"));
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        // 上游睡 6 秒；我方整请求 5 秒截止。若只设了连接超时，这里会等到 6 秒后成功，
        // 于是浏览器早已超时、票据却已被消费——这条断言防的就是那个回归。
        assertThat(elapsedMs).isLessThan(6000);
        assertThat(elapsedMs).isGreaterThanOrEqualTo(4000);
    }

    @Test
    @DisplayName("上游 200 但没给 username：502，不猜测身份")
    void missingUsernameIsBadGateway() throws Exception {
        exchange("nouser")
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("SSO_UPSTREAM_UNAVAILABLE"));
    }

    // ---------- 落地页（开放重定向防护） ----------

    @Test
    @DisplayName("落地页只接受站内相对路径，其余一律回落默认值")
    void landingPathIsNormalized() throws Exception {
        for (String evil : new String[] {"https://evil.example.com", "//evil.example.com", "/a/../b",
                "javascript:alert(1)", "/ok/../evil"}) {
            MvcResult result = exchange("landing:landing-user|" + evil)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.landingPath").value("/overview"))
                    .andReturn();
            assertThat(dataNode(result).get("landingPath").asText()).isEqualTo("/overview");
        }
        exchange("landing:landing-user|/tasks")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.landingPath").value("/tasks"));
    }

    // ---------- 限流 ----------

    @Test
    @DisplayName("令牌桶打空后：429，且不留半开许可")
    void rateLimitedAfterBurst() throws Exception {
        int burst = ssoProperties.rateLimitBurst();
        for (int i = 0; i < burst; i++) {
            assertThat(rateLimiter.tryAcquire()).isTrue();
            rateLimiter.release();
        }
        exchange("ok:rate-limited-user")
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("SSO_RATE_LIMITED"));
        // 被拒的请求不该把在飞许可吃掉（吃掉了后续正常登录会一直 429）
        assertThat(rateLimiter.availableInflight()).isEqualTo(ssoProperties.maxInflight());
    }

    // ---------- 审计 ----------

    @Test
    @DisplayName("审计：成功留痕并脱敏；匿名 401 不刷表；账号侧失败必留痕")
    void auditIsRecordedAndRedacted() throws Exception {
        // 1) 成功：留一条，detail 里用户名是脱敏的
        exchange("ok:audit-user").andExpect(status().isOk());
        assertThat(auditCount("SSO_LOGIN_SUCCESS", null)).isEqualTo(1);
        String successDetail = jdbcTemplate.queryForObject(
                "SELECT detail FROM sync_audit_log WHERE action = 'SSO_LOGIN_SUCCESS'", String.class);
        assertThat(successDetail).doesNotContain("ok:audit-user").doesNotContain(PSK);

        // 2) 匿名失败（票据无效）：**不**写审计。
        //    与 AuthFilter 的决策一致：没有可信身份 + 公开接口 → 记下来既无法归属，又会被人刷满审计表
        exchange("bad").andExpect(status().isUnauthorized());
        assertThat(auditCount("SSO_LOGIN_FAILED", null)).isZero();

        // 3) 账号侧失败（账号存在、可归属）：必须留痕
        insertUser("audit-disabled", "VIEWER", false, true);
        exchange("ok:audit-disabled")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SSO_USER_DISABLED"));
        assertThat(auditCount("SSO_LOGIN_FAILED", "reason=DISABLED")).isEqualTo(1);

        // 4) 归属不能是 system（那是"平台后台动作"的语义）
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT actor FROM sync_audit_log WHERE action LIKE 'SSO_%'");
        assertThat(rows).isNotEmpty();
        for (Map<String, Object> row : rows) {
            assertThat(String.valueOf(row.get("actor"))).isNotEqualTo("system");
        }
    }

    // ---------- helpers ----------

    private org.springframework.test.web.servlet.ResultActions exchange(String ticket) throws Exception {
        return mockMvc.perform(post("/api/v1/auth/sso/exchange")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("ticket", ticket))));
    }

    private JsonNode dataNode(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString()).get("data");
    }

    private int auditCount(String action, String detailFragment) {
        if (detailFragment == null) {
            Integer n = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM sync_audit_log WHERE action = ?", Integer.class, action);
            return n == null ? 0 : n;
        }
        Integer n = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM sync_audit_log WHERE action = ? AND detail LIKE ?",
                Integer.class, action, "%" + detailFragment + "%");
        return n == null ? 0 : n;
    }

    private int sessionCount() {
        Integer n = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM sync_audit_log WHERE action = 'SSO_LOGIN_SUCCESS'", Integer.class);
        return n == null ? 0 : n;
    }

    private void insertUser(String username, String role, boolean enabled, boolean ssoAllowed) {
        String now = java.time.Instant.now().toString();
        jdbcTemplate.update("""
                INSERT INTO sync_user (id, username, display_name, password_hash, role, enabled,
                                       failed_attempts, locked_until, last_login_at, created_at, updated_at,
                                       sso_login_allowed, source)
                VALUES (?,?,?,?,?,?,0,NULL,NULL,?,?,?,?)
                """,
                "usr_test_" + username, username, username,
                "$2a$10$N9qo8uLOickgx2ZMRZoMyeIjZAgcfl7p92ldGxad68LJZdL17lhWy",
                role, enabled ? 1 : 0, now, now, ssoAllowed ? 1 : 0, "password");
    }
}
