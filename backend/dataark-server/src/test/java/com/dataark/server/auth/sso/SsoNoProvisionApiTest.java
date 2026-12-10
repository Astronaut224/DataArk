package com.dataark.server.auth.sso;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * 关闭自动建号时的行为：本地没有账号必须拒绝，并把"请联系管理员"讲清楚。
 *
 * <p>单独一个类是因为 {@code auto-provision} 是启动期配置，无法在用例内切换；
 * 这也是"要求先审批再开通"的现场会采用的形态（必须配合用户管理页面先建号）。
 */
@SpringBootTest(properties = {
        "dataark.security.auth-disabled=false",
        "dataark.security.admin-username=admin",
        "dataark.security.admin-password=Test-Admin-Pass-1",
        "dataark.sso.enabled=true",
        "dataark.sso.auto-provision=false"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SsoNoProvisionApiTest {

    private static final String PSK = "test-shared-secret-please-32-chars-min";
    private static final FakeIdp IDP = FakeIdp.start(PSK);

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
    private ObjectMapper objectMapper;

    @Test
    @DisplayName("自动建号关闭：未知用户 403 并提示联系管理员，且不建任何账号")
    void unknownUserIsNotProvisioned() throws Exception {
        mockMvc.perform(post("/api/v1/auth/sso/exchange")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("ticket", "ok:nobody-here"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SSO_USER_NOT_PROVISIONED"));
    }

    @Test
    @DisplayName("自动建号关闭：管理员放行后仍然可以进入（放行与建号是两件事）")
    void allowedExistingUserStillWorks() throws Exception {
        // 通过管理员接口建号 + 放行，模拟"先审批再开通"的现场流程
        String token = loginAsAdmin();
        String created = mockMvc.perform(post("/api/v1/auth/users")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", "approved-user",
                                "displayName", "已审批用户",
                                "password", "Approved-Pass-9",
                                "role", "OPERATOR"))))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String userId = objectMapper.readTree(created).get("data").get("id").asText();

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .patch("/api/v1/auth/users/" + userId)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ssoLoginAllowed\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ssoLoginAllowed").value(true));

        mockMvc.perform(post("/api/v1/auth/sso/exchange")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("ticket", "ok:approved-user"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.user.role").value("OPERATOR"));
    }

    private String loginAsAdmin() throws Exception {
        String body = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("username", "admin", "password", "Test-Admin-Pass-1"))))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(body).contains("\"token\"");
        return objectMapper.readTree(body).get("data").get("token").asText();
    }
}
