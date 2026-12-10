package com.dataark.server.auth.sso;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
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
 * 统一登录设置（P1 配置面）验收。
 *
 * <p>这个上下文刻意把**环境变量侧设为"已启用且完整"**（enabled=true + 真地址 + 真密钥），
 * 因为要验证的最危险方向是：`环境变量开着 → 管理员在界面关掉 → 必须真的关掉`。
 * 反过来（env 关、界面开）只是便利性问题，不验证这一条不足以证明"界面说了算"。
 */
@SpringBootTest(properties = {
        "dataark.security.auth-disabled=false",
        "dataark.security.admin-username=admin",
        "dataark.security.admin-password=Test-Admin-Pass-1",
        "dataark.security.master-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
        "dataark.security.master-key-id=k-test",
        // 环境变量侧：完整可用
        "dataark.sso.enabled=true",
        "dataark.sso.auto-provision=true",
        "dataark.sso.rate-limit-burst=200",
        "dataark.sso.rate-limit-per-minute=1"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SsoSettingApiTest {

    private static final String ENV_PSK = "env-shared-secret-0123456789abcdef";
    private static final String NEW_PSK = "ui-shared-secret-fedcba9876543210";
    private static final FakeIdp IDP = FakeIdp.start(ENV_PSK);

    @DynamicPropertySource
    static void ssoProperties(DynamicPropertyRegistry registry) {
        registry.add("dataark.sso.verify-url", IDP::verifyUrl);
        registry.add("dataark.sso.shared-secret", () -> ENV_PSK);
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
    private ObjectMapper objectMapper;

    @BeforeEach
    void resetState() {
        rateLimiter.reset();
        jdbcTemplate.update("DELETE FROM sync_audit_log");
        // 每个用例都从"界面还没接管"开始，否则前一用例写入的配置会决定后一用例的基础状态
        jdbcTemplate.update("DELETE FROM sso_setting");
        jdbcTemplate.update("DELETE FROM sync_user WHERE username NOT IN ('admin', 'op-user')");
        jdbcTemplate.update("UPDATE sync_user SET sso_login_allowed = 0 WHERE username = 'admin'");
    }

    @Test
    @DisplayName("未在界面保存过：回显环境变量配置，来源标 ENV")
    void viewFallsBackToEnv() throws Exception {
        String token = loginAdmin();
        mockMvc.perform(get("/api/v1/auth/sso/setting").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.source").value("ENV"))
                .andExpect(jsonPath("$.data.enabled").value(true))
                .andExpect(jsonPath("$.data.pskConfigured").value(true))
                .andExpect(jsonPath("$.data.autoProvision").value(true));
    }

    @Test
    @DisplayName("★ 环境变量开着，界面关掉必须真的关掉（否则「关闭」是个假开关）")
    void uiDisabledOverridesEnvEnabled() throws Exception {
        String token = loginAdmin();
        save(token, Map.of("enabled", false, "verifyUrl", IDP.verifyUrl()));

        mockMvc.perform(get("/api/v1/auth/sso/setting").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data.source").value("UI"))
                .andExpect(jsonPath("$.data.enabled").value(false));

        // 换票必须被拒绝：环境变量里的 enabled=true 不能把它救回来
        exchange("ok:anyone")
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("SSO_DISABLED"));
    }

    @Test
    @DisplayName("★ 界面保存后立即生效（不重启）：改密钥后能换票成功")
    void savingTakesEffectImmediately() throws Exception {
        String token = loginAdmin();
        save(token, Map.of("enabled", true, "verifyUrl", IDP.verifyUrl(), "psk", NEW_PSK,
                "autoProvision", true, "defaultLandingPath", "/overview"));

        // FakeIdp 只认 ENV_PSK；这里改成 NEW_PSK 后应当验票失败（401），
        // 说明**用的确实是界面里那串密钥**，而不是环境变量里的
        exchange("ok:someone")
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("SSO_TICKET_INVALID"));

        // 改回与环境变量一致的密钥，换票立刻通 —— 全程没有重启
        save(token, Map.of("enabled", true, "verifyUrl", IDP.verifyUrl(), "psk", ENV_PSK,
                "autoProvision", true));
        exchange("ok:someone-else")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.user.role").value("VIEWER"))
                .andExpect(jsonPath("$.data.user.source").value("sso"));
    }

    @Test
    @DisplayName("密钥只写不读：任何响应都不回显密钥明文")
    void secretIsNeverEchoed() throws Exception {
        String token = loginAdmin();
        MvcResult saved = save(token, Map.of("enabled", true, "verifyUrl", IDP.verifyUrl(), "psk", NEW_PSK))
                .andReturn();
        assertThat(saved.getResponse().getContentAsString()).doesNotContain(NEW_PSK);

        MvcResult view = mockMvc.perform(get("/api/v1/auth/sso/setting")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data.pskConfigured").value(true))
                .andReturn();
        assertThat(view.getResponse().getContentAsString()).doesNotContain(NEW_PSK).doesNotContain(ENV_PSK);
    }

    @Test
    @DisplayName("密钥留空 = 保持不变（界面上那句「留空保持」）")
    void blankSecretKeepsExisting() throws Exception {
        String token = loginAdmin();
        save(token, Map.of("enabled", true, "verifyUrl", IDP.verifyUrl(), "psk", ENV_PSK));
        // 只改落地页，不传 psk
        save(token, Map.of("enabled", true, "verifyUrl", IDP.verifyUrl(), "defaultLandingPath", "/tasks"));

        mockMvc.perform(get("/api/v1/auth/sso/setting").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data.pskConfigured").value(true))
                .andExpect(jsonPath("$.data.defaultLandingPath").value("/tasks"));
    }

    @Test
    @DisplayName("清除密钥：之后 SSO 不可用，直到重新录入")
    void clearingSecretDisablesSso() throws Exception {
        String token = loginAdmin();
        save(token, Map.of("enabled", true, "verifyUrl", IDP.verifyUrl(), "psk", ENV_PSK));
        save(token, Map.of("enabled", true, "verifyUrl", IDP.verifyUrl(), "clearPsk", true));

        mockMvc.perform(get("/api/v1/auth/sso/setting").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data.pskConfigured").value(false));
        exchange("ok:someone").andExpect(status().isServiceUnavailable());
    }

    @Test
    @DisplayName("验票地址必须是 http(s) 绝对地址；落地页非法值回落默认")
    void validatesUrlAndLanding() throws Exception {
        String token = loginAdmin();
        save(token, Map.of("enabled", true, "verifyUrl", "ftp://x/y"))
                .andExpect(status().isBadRequest());
        save(token, Map.of("enabled", true, "verifyUrl", "not-a-url"))
                .andExpect(status().isBadRequest());

        save(token, Map.of("enabled", true, "verifyUrl", IDP.verifyUrl(),
                "psk", ENV_PSK, "defaultLandingPath", "https://evil.example.com"));
        mockMvc.perform(get("/api/v1/auth/sso/setting").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data.defaultLandingPath").value("/overview"));
    }

    @Test
    @DisplayName("保存留审计，且审计里不出现密钥")
    void savingIsAuditedWithoutSecret() throws Exception {
        String token = loginAdmin();
        save(token, Map.of("enabled", true, "verifyUrl", IDP.verifyUrl(), "psk", NEW_PSK));

        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM sync_audit_log WHERE action = 'SSO_SETTING_SAVED'", Integer.class);
        assertThat(count).isEqualTo(1);
        String detail = jdbcTemplate.queryForObject(
                "SELECT detail FROM sync_audit_log WHERE action = 'SSO_SETTING_SAVED'", String.class);
        assertThat(detail).contains("pskAction=set").doesNotContain(NEW_PSK).doesNotContain(ENV_PSK);
    }

    @Test
    @DisplayName("只有 ADMIN 能读改配置")
    void operatorCannotTouchSettings() throws Exception {
        String adminToken = loginAdmin();
        String operatorToken = createOperatorAndLogin(adminToken);

        mockMvc.perform(get("/api/v1/auth/sso/setting").header("Authorization", "Bearer " + operatorToken))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/v1/auth/sso/setting")
                        .header("Authorization", "Bearer " + operatorToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":false}"))
                .andExpect(status().isForbidden());
    }

    // ---------------- helpers ----------------

    private String loginAdmin() throws Exception {
        return login("admin", "Test-Admin-Pass-1");
    }

    private String login(String username, String password) throws Exception {
        String body = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("username", username, "password", password))))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(body).get("data").get("token").asText();
    }

    private String createOperatorAndLogin(String adminToken) throws Exception {
        // 幂等：用例间可能已存在
        Integer existing = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM sync_user WHERE username = 'op-user'", Integer.class);
        if (existing == null || existing == 0) {
            mockMvc.perform(post("/api/v1/auth/users")
                            .header("Authorization", "Bearer " + adminToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "username", "op-user", "displayName", "op", "password",
                                    "Op-User-Pass-1", "role", "OPERATOR"))))
                    .andExpect(status().isCreated());
        }
        return login("op-user", "Op-User-Pass-1");
    }

    private org.springframework.test.web.servlet.ResultActions save(String token, Map<String, Object> payload)
            throws Exception {
        return mockMvc.perform(put("/api/v1/auth/sso/setting")
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new LinkedHashMap<>(payload))));
    }

    private org.springframework.test.web.servlet.ResultActions exchange(String ticket) throws Exception {
        return mockMvc.perform(post("/api/v1/auth/sso/exchange")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("ticket", ticket))));
    }
}
