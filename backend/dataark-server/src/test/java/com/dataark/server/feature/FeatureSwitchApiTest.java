package com.dataark.server.feature;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * 运维中心功能开关接口验收（ADR-0066）。
 *
 * <p>守住四件事，而不是"能存取"：
 * <ol>
 *   <li><b>默认值可见且默认关闭</b>：未覆盖时 Flink SQL 接口仍 403；</li>
 *   <li><b>打开立即生效且留审计</b>：不是只写进表里好看；</li>
 *   <li><b>改回默认值 = 删除覆盖</b>：以后改配置/环境变量依然生效；</li>
 *   <li><b>写仅 ADMIN</b>：OPERATOR 可读不可写。</li>
 * </ol>
 */
@SpringBootTest(properties = {
        "dataark.security.auth-disabled=false",
        "dataark.security.admin-username=admin",
        "dataark.security.admin-password=Test-Admin-Pass-1"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class FeatureSwitchApiTest {

    private static final String ADMIN = "admin";
    private static final String ADMIN_PASSWORD = "Test-Admin-Pass-1";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void resetState() {
        // 同一 Spring 上下文内多个用例共用一份 SQLite：不清掉覆盖行会互相污染
        jdbcTemplate.update("DELETE FROM feature_switch");
    }

    @Test
    @DisplayName("未覆盖时：Flink SQL 开关等于配置默认值（关闭），overridden=false")
    void defaultsAreVisibleAndFlinkSqlIsClosed() throws Exception {
        String token = login(ADMIN, ADMIN_PASSWORD);

        mockMvc.perform(auth(get("/api/v1/features"), token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].key").value("flink-sql"))
                .andExpect(jsonPath("$.data[0].name").value("Flink SQL 流式任务"))
                .andExpect(jsonPath("$.data[0].enabled").value(false))
                .andExpect(jsonPath("$.data[0].defaultEnabled").value(false))
                .andExpect(jsonPath("$.data[0].overridden").value(false))
                .andExpect(jsonPath("$.data[0].updatedBy").doesNotExist())
                .andExpect(jsonPath("$.data[0].description").isNotEmpty())
                .andExpect(jsonPath("$.data[0].effectHint").isNotEmpty());

        mockMvc.perform(auth(get("/api/v1/features"), token))
                .andExpect(jsonPath("$.data[1].key").value("etl"))
                .andExpect(jsonPath("$.data[1].name").value("ETL 数据转换（CDC 任务）"))
                .andExpect(jsonPath("$.data[1].enabled").value(false))
                .andExpect(jsonPath("$.data[1].defaultEnabled").value(false))
                .andExpect(jsonPath("$.data[1].overridden").value(false));

        mockMvc.perform(auth(get("/api/v1/flink-sql/capabilities"), token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FLINK_SQL_DISABLED"));
    }

    @Test
    @DisplayName("ETL 开关：页面打开后 /api/v1/etl/** 立即可用，关闭后 403，恢复默认删除覆盖并留审计")
    void etlSwitchTakesEffectAndAudited() throws Exception {
        String token = login(ADMIN, ADMIN_PASSWORD);
        int auditsBefore = audits();

        mockMvc.perform(auth(get("/api/v1/etl/capabilities"), token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ETL_DISABLED"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("运维中心")));

        mockMvc.perform(auth(put("/api/v1/features/etl"), token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.key").value("etl"))
                .andExpect(jsonPath("$.data.enabled").value(true))
                .andExpect(jsonPath("$.data.overridden").value(true))
                .andExpect(jsonPath("$.data.updatedBy").value(ADMIN));

        mockMvc.perform(auth(get("/api/v1/etl/capabilities"), token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("OK"));
        assertThat(rows()).as("ETL 覆盖应落库").isEqualTo(1);
        assertThat(audits()).isEqualTo(auditsBefore + 1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT object_id FROM sync_audit_log WHERE action = 'FEATURE_SWITCH_UPDATE'"
                        + " ORDER BY created_at DESC LIMIT 1", String.class))
                .isEqualTo("etl");

        mockMvc.perform(auth(put("/api/v1/features/etl"), token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(false))
                .andExpect(jsonPath("$.data.overridden").value(false));
        assertThat(rows()).as("恢复默认应删除覆盖行").isZero();
        mockMvc.perform(auth(get("/api/v1/etl/capabilities"), token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ETL_DISABLED"));
        assertThat(audits()).isEqualTo(auditsBefore + 2);
    }

    @Test
    @DisplayName("打开立即生效并留审计；关闭回到默认值会删除覆盖行")
    void enableTakesEffectAuditedAndResetRemovesOverride() throws Exception {
        String token = login(ADMIN, ADMIN_PASSWORD);
        int auditsBefore = audits();

        mockMvc.perform(auth(put("/api/v1/features/flink-sql"), token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(true))
                .andExpect(jsonPath("$.data.defaultEnabled").value(false))
                .andExpect(jsonPath("$.data.overridden").value(true))
                .andExpect(jsonPath("$.data.updatedBy").value(ADMIN))
                .andExpect(jsonPath("$.data.updatedAt").isNotEmpty());

        // 生效：同一个进程内无需重启，能力清单不再 403
        mockMvc.perform(auth(get("/api/v1/flink-sql/capabilities"), token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("OK"));
        assertThat(rows()).as("与默认值不同的覆盖应落库").isEqualTo(1);
        assertThat(audits()).as("修改功能开关必须留一条审计").isEqualTo(auditsBefore + 1);

        // 再读一次：值来自库而不是内存缓存
        mockMvc.perform(auth(get("/api/v1/features"), token))
                .andExpect(jsonPath("$.data[0].enabled").value(true));

        // 改回默认值（false）：删除覆盖行，能力闸门重新关闭
        mockMvc.perform(auth(put("/api/v1/features/flink-sql"), token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(false))
                .andExpect(jsonPath("$.data.overridden").value(false))
                .andExpect(jsonPath("$.data.updatedBy").doesNotExist());
        assertThat(rows()).as("等于默认值的写入不应保留覆盖行").isZero();
        mockMvc.perform(auth(get("/api/v1/flink-sql/capabilities"), token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FLINK_SQL_DISABLED"));
        assertThat(audits()).isEqualTo(auditsBefore + 2);
    }

    @Test
    @DisplayName("权限：OPERATOR 可读不可写（403），且开关不被改动")
    void operatorCanReadButNotWrite() throws Exception {
        String adminToken = login(ADMIN, ADMIN_PASSWORD);
        String username = "op-" + UUID.randomUUID().toString().substring(0, 8);
        Map<String, Object> user = new LinkedHashMap<>();
        user.put("username", username);
        user.put("displayName", "运营");
        user.put("password", "Operator-Pass-9");
        user.put("role", "OPERATOR");
        mockMvc.perform(auth(post("/api/v1/auth/users"), adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(user)))
                .andExpect(status().isCreated());

        String operatorToken = login(username, "Operator-Pass-9");
        mockMvc.perform(auth(get("/api/v1/features"), operatorToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].key").value("flink-sql"));
        mockMvc.perform(auth(put("/api/v1/features/flink-sql"), operatorToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"))
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("只有 ADMIN")));
        assertThat(rows()).as("被拒绝的写不能落库").isZero();
    }

    @Test
    @DisplayName("未知 key → 404 FEATURE_NOT_FOUND；缺 enabled → 400")
    void rejectsUnknownKeyAndMissingField() throws Exception {
        String token = login(ADMIN, ADMIN_PASSWORD);

        mockMvc.perform(auth(put("/api/v1/features/not-a-feature"), token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("FEATURE_NOT_FOUND"));

        mockMvc.perform(auth(put("/api/v1/features/flink-sql"), token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    // ------------------------------------------------------------------ 辅助

    private int rows() {
        Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM feature_switch", Integer.class);
        return count == null ? 0 : count;
    }

    private int audits() {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM sync_audit_log WHERE action = 'FEATURE_SWITCH_UPDATE'", Integer.class);
        return count == null ? 0 : count;
    }

    private MockHttpServletRequestBuilder auth(MockHttpServletRequestBuilder builder, String token) {
        return builder.header("Authorization", "Bearer " + token);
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
