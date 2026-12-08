package com.dataark.server.health;

import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.both;
import static org.hamcrest.Matchers.emptyOrNullString;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dataark.server.common.web.TraceIdFilter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 健康检查接口的集成测试：走完整 Spring 上下文，验证统一响应包装、Maven 资源过滤后的版本号、
 * profile 上报与 traceId 三处一致性。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class HealthApiTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    @DisplayName("GET /api/v1/health 返回 UP 与统一响应包装")
    void healthReturnsUpEnvelope() throws Exception {
        mockMvc.perform(get("/api/v1/health"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.message").value("ok"))
                .andExpect(jsonPath("$.data.status").value("UP"))
                .andExpect(jsonPath("$.data.application").value("dataark-server"))
                // 版本号来自 Maven 资源过滤；若过滤失效会得到 "@project.version@"，此处直接拦截
                .andExpect(jsonPath("$.data.version").value(matchesPattern("\\d+\\.\\d+\\.\\d+([-.][A-Za-z0-9]+)*")))
                // 构建标识：未注入时必须是 unknown，注入后是短 SHA（工作区不干净时带 +dirty）。
                // 两种都允许，但 "@dataark.build.commit@" 这类未替换的占位符必须被拦下 —— 见下一条用例
                .andExpect(jsonPath("$.data.commit")
                        .value(matchesPattern("unknown|[0-9a-f]{7,40}(\\+dirty)?")))
                .andExpect(jsonPath("$.data.buildTime")
                        .value(matchesPattern("unknown|\\d{4}-\\d{2}-\\d{2}T[0-9:.]+Z")))
                .andExpect(jsonPath("$.data.profile").value("test"))
                .andExpect(jsonPath("$.data.javaVersion").value(matchesPattern("21.*")))
                .andExpect(jsonPath("$.data.startedAt").value(not(emptyOrNullString())))
                .andExpect(jsonPath("$.data.uptimeSeconds").value(greaterThanOrEqualTo(0)))
                .andExpect(jsonPath("$.traceId").value(matchesPattern("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")));
    }

    @Test
    @DisplayName("响应头 X-Trace-Id 与响应体 traceId 一致")
    void traceIdIsConsistentBetweenHeaderAndBody() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/health"))
                .andExpect(status().isOk())
                .andReturn();

        String headerTraceId = result.getResponse().getHeader(TraceIdFilter.HEADER_NAME);
        String body = result.getResponse().getContentAsString();

        org.assertj.core.api.Assertions.assertThat(headerTraceId).isNotBlank();
        org.assertj.core.api.Assertions.assertThat(body).contains("\"traceId\":\"" + headerTraceId + "\"");
    }

    @Test
    @DisplayName("合法调用方 traceId 被透传（便于跨系统串联日志）")
    void incomingTraceIdIsPropagated() throws Exception {
        String incoming = "t001-trace-abc123";

        mockMvc.perform(get("/api/v1/health").header(TraceIdFilter.HEADER_NAME, incoming))
                .andExpect(status().isOk())
                .andExpect(header().string(TraceIdFilter.HEADER_NAME, incoming))
                .andExpect(jsonPath("$.traceId").value(incoming));
    }

    @Test
    @DisplayName("非法 traceId（含空格/特殊字符）被替换，避免日志注入")
    void unsafeTraceIdIsReplaced() throws Exception {
        String unsafe = "bad trace id!";

        mockMvc.perform(get("/api/v1/health").header(TraceIdFilter.HEADER_NAME, unsafe))
                .andExpect(status().isOk())
                .andExpect(header().string(TraceIdFilter.HEADER_NAME, both(not(unsafe)).and(
                        matchesPattern("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))));
    }

    @Test
    @DisplayName("构建标识不得残留未替换的占位符（资源过滤失效时立刻失败）")
    void buildIdentityIsNeverAnUnresolvedPlaceholder() throws Exception {
        // 现场分不清"装的是哪个包"的根因之一，就是过滤没生效、接口把 @xxx@ 原样吐出来。
        // 这里不假设注入值，只钉住"绝不能是占位符"这一条不变量。
        MvcResult result = mockMvc.perform(get("/api/v1/health"))
                .andExpect(status().isOk())
                .andReturn();

        String body = result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        org.assertj.core.api.Assertions.assertThat(body)
                .as("健康响应里出现 @...@ 说明资源过滤没生效，字段值不可信")
                .doesNotContain("@project.version@")
                .doesNotContain("@dataark.build.version@")
                .doesNotContain("@dataark.build.commit@")
                .doesNotContain("@dataark.build.time@");
    }
}
