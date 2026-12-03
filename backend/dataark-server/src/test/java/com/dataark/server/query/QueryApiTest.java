package com.dataark.server.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.api.ErrorCodes;
import com.dataark.server.query.dto.QueryColumn;
import com.dataark.server.query.dto.QueryResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * 只读查询接口契约（ADR-0042）。
 *
 * <p>服务层被 mock：这里验的是"HTTP 契约与错误映射"——参数怎么进来、结果怎么出去、
 * 拒绝时返回什么状态码。真正的 SQL 行为由 {@code SqlReadOnlyGuardTest}（守卫）、
 * {@code QueryExecutionServiceTest}（真 JDBC）与端到端环境覆盖。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class QueryApiTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private QueryExecutionService queryService;

    private static QueryResult result() {
        // 注意：List.of 不允许 null 元素，而这里要验证"SQL NULL 在 JSON 里是 null"，
        // 所以第二行必须用 Arrays.asList
        return new QueryResult(
                List.of(new QueryColumn("id", "BIGINT"), new QueryColumn("name", "VARCHAR")),
                List.of(List.of("9007199254740992", "alice"), Arrays.asList(2, null)),
                2, false, 12, List.of());
    }

    @Test
    @DisplayName("执行只读 SQL：返回列/行/截断标记/耗时")
    void runsQuery() throws Exception {
        when(queryService.run(eq("ds_1"), any())).thenReturn(result());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sql", "SELECT id, name FROM orders");
        body.put("maxRows", 100);

        mockMvc.perform(post("/api/v1/datasources/ds_1/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rowCount").value(2))
                .andExpect(jsonPath("$.data.truncated").value(false))
                .andExpect(jsonPath("$.data.columns[0].name").value("id"))
                .andExpect(jsonPath("$.data.columns[0].type").value("BIGINT"))
                .andExpect(jsonPath("$.data.rows[0][0]").value("9007199254740992"))
                .andExpect(jsonPath("$.data.rows[1][1]").doesNotExist())
                .andExpect(jsonPath("$.data.elapsedMs").value(12));
    }

    @Test
    @DisplayName("SQL 为空：400 且走校验错误")
    void rejectsBlankSql() throws Exception {
        mockMvc.perform(post("/api/v1/datasources/ds_1/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("sql", " "))))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("守卫拒绝写语句：400 + 明确说明平台不提供写操作")
    void rejectsWriteStatement() throws Exception {
        when(queryService.run(eq("ds_1"), any()))
                .thenThrow(ApiException.badRequest("只允许只读查询（SELECT / WITH / SHOW / DESC / EXPLAIN）"));

        mockMvc.perform(post("/api/v1/datasources/ds_1/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("sql", "DELETE FROM orders"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("只允许只读查询")));
    }

    @Test
    @DisplayName("超时/远端错误：502 + QUERY_FAILED")
    void mapsRemoteFailure() throws Exception {
        when(queryService.run(eq("ds_1"), any()))
                .thenThrow(new ApiException(HttpStatus.BAD_GATEWAY, ErrorCodes.QUERY_FAILED,
                        "查询超时（超过 10 秒）"));

        mockMvc.perform(post("/api/v1/datasources/ds_1/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("sql", "SELECT 1"))))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value(ErrorCodes.QUERY_FAILED))
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("超时")));
    }

    @Test
    @DisplayName("并发已满：429 + QUERY_BUSY（明确拒绝而不是排队）")
    void reportsBusy() throws Exception {
        when(queryService.run(eq("ds_1"), any()))
                .thenThrow(new ApiException(HttpStatus.TOO_MANY_REQUESTS, ErrorCodes.QUERY_BUSY,
                        "查询并发已达上限（4），请稍后再试"));

        mockMvc.perform(post("/api/v1/datasources/ds_1/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("sql", "SELECT 1"))))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value(ErrorCodes.QUERY_BUSY));
    }

    @Test
    @DisplayName("表数据分页：limit/offset/orderBy/order 透传到服务层")
    void browsesTableRows() throws Exception {
        when(queryService.rows(eq("ds_1"), eq("orders"), eq(100), eq(200), eq("id"), eq("DESC")))
                .thenReturn(result());

        mockMvc.perform(get("/api/v1/datasources/ds_1/tables/orders/rows")
                        .param("limit", "100")
                        .param("offset", "200")
                        .param("orderBy", "id")
                        .param("order", "DESC"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rowCount").value(2));

        verify(queryService).rows("ds_1", "orders", 100, 200, "id", "DESC");
    }

    @Test
    @DisplayName("表数据分页：不带任何可选参数时默认值由服务层决定")
    void browsesWithDefaults() throws Exception {
        when(queryService.rows(eq("ds_1"), eq("orders"), isNull(), isNull(), isNull(), isNull()))
                .thenReturn(result());

        mockMvc.perform(get("/api/v1/datasources/ds_1/tables/orders/rows"))
                .andExpect(status().isOk());

        verify(queryService).rows("ds_1", "orders", null, null, null, null);
    }

    @Test
    @DisplayName("数据源不存在：404")
    void reportsMissingDatasource() throws Exception {
        when(queryService.run(eq("ds_x"), any()))
                .thenThrow(ApiException.notFound("数据源不存在: ds_x"));

        mockMvc.perform(post("/api/v1/datasources/ds_x/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("sql", "SELECT 1"))))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("响应里不出现连接串或口令")
    void doesNotLeakSecrets() throws Exception {
        when(queryService.run(eq("ds_1"), any())).thenReturn(result());

        String body = mockMvc.perform(post("/api/v1/datasources/ds_1/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("sql", "SELECT 1"))))
                .andReturn().getResponse().getContentAsString();

        assertThat(body).doesNotContain("jdbc:").doesNotContain("password");
    }
}
