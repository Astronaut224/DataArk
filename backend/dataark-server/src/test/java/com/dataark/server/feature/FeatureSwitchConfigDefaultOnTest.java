package com.dataark.server.feature;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * 配置默认值为 true 时，库覆盖 false 必须能**关掉**功能；恢复默认（true）删除覆盖。
 *
 * <p>与 {@link FeatureSwitchApiTest} 互补：那边验「默认关闭 → 页面打开」，
 * 这边验「默认开启 → 页面关闭」，证明覆盖方向不写死。
 */
@SpringBootTest(properties = {
        "dataark.security.auth-disabled=false",
        "dataark.security.admin-username=admin",
        "dataark.security.admin-password=Test-Admin-Pass-1",
        "dataark.flink-sql.enabled=true"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class FeatureSwitchConfigDefaultOnTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void resetState() {
        jdbcTemplate.update("DELETE FROM feature_switch");
    }

    @Test
    @DisplayName("配置默认 true：默认放行；页面关闭后 403 且 overridden=true；恢复默认删除覆盖")
    void overrideCanTurnOffConfigDefaultOn() throws Exception {
        String token = login();

        mockMvc.perform(auth(get("/api/v1/flink-sql/capabilities"), token))
                .andExpect(status().isOk());
        mockMvc.perform(auth(get("/api/v1/features"), token))
                .andExpect(jsonPath("$.data[0].enabled").value(true))
                .andExpect(jsonPath("$.data[0].defaultEnabled").value(true))
                .andExpect(jsonPath("$.data[0].overridden").value(false));

        mockMvc.perform(auth(put("/api/v1/features/flink-sql"), token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(false))
                .andExpect(jsonPath("$.data.defaultEnabled").value(true))
                .andExpect(jsonPath("$.data.overridden").value(true));
        mockMvc.perform(auth(get("/api/v1/flink-sql/capabilities"), token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FLINK_SQL_DISABLED"));

        mockMvc.perform(auth(put("/api/v1/features/flink-sql"), token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(true))
                .andExpect(jsonPath("$.data.overridden").value(false));
        mockMvc.perform(auth(get("/api/v1/flink-sql/capabilities"), token))
                .andExpect(status().isOk());
    }

    private MockHttpServletRequestBuilder auth(MockHttpServletRequestBuilder builder, String token) {
        return builder.header("Authorization", "Bearer " + token);
    }

    private String login() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("username", "admin", "password", "Test-Admin-Pass-1"))))
                .andReturn();
        String body = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).as("登录失败: %s", body).isEqualTo(200);
        return objectMapper.readTree(body).path("data").path("token").asText();
    }
}
