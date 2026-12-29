package com.dataark.server.task.flinksql;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * 默认关闭状态（dataark.flink-sql.enabled=false）：入口 API 必须 403 + FLINK_SQL_DISABLED。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class FlinkSqlDisabledApiTest {

    @Autowired
    private MockMvc mvc;

    @Test
    @DisplayName("能力清单：403 + FLINK_SQL_DISABLED（不是 400/500）")
    void capabilitiesForbiddenByDefault() throws Exception {
        mvc.perform(get("/api/v1/flink-sql/capabilities"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FLINK_SQL_DISABLED"));
    }

    @Test
    @DisplayName("草稿校验：403 + FLINK_SQL_DISABLED，不读取数据源/元数据")
    void validateForbiddenByDefault() throws Exception {
        mvc.perform(post("/api/v1/flink-sql/validate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sourceDatasourceId\":\"s\",\"leftTable\":\"a\","
                                + "\"rightTable\":\"b\",\"sinkDatasourceId\":\"t\","
                                + "\"sinkTable\":\"c\",\"sqlText\":\"SELECT a.id FROM a a\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FLINK_SQL_DISABLED"));
    }

    @Test
    @DisplayName("R3-T02/R3-T03 任务/版本/复验/运行接口：功能关闭全部 403")
    void taskEndpointsForbiddenByDefault() throws Exception {
        String body = "{\"name\":\"任务\",\"sourceDatasourceId\":\"s\",\"leftTable\":\"a\","
                + "\"rightTable\":\"b\",\"sinkDatasourceId\":\"t\",\"sinkTable\":\"c\","
                + "\"sqlText\":\"SELECT a.id FROM a a\"}";
        String base = "/api/v1/flink-sql/tasks";

        mvc.perform(get(base))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FLINK_SQL_DISABLED"));
        mvc.perform(post(base).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FLINK_SQL_DISABLED"));
        mvc.perform(get(base + "/fsql_x"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FLINK_SQL_DISABLED"));
        mvc.perform(put(base + "/fsql_x").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FLINK_SQL_DISABLED"));
        mvc.perform(delete(base + "/fsql_x"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FLINK_SQL_DISABLED"));
        mvc.perform(get(base + "/fsql_x/versions"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FLINK_SQL_DISABLED"));
        mvc.perform(get(base + "/fsql_x/versions/1"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FLINK_SQL_DISABLED"));
        mvc.perform(post(base + "/fsql_x/validate"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FLINK_SQL_DISABLED"));
        mvc.perform(post(base + "/fsql_x/runs"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FLINK_SQL_DISABLED"));
        mvc.perform(get(base + "/fsql_x/runs"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FLINK_SQL_DISABLED"));
        mvc.perform(get("/api/v1/flink-sql/runs/fsqlrun_x"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FLINK_SQL_DISABLED"));
        mvc.perform(post("/api/v1/flink-sql/runs/fsqlrun_x/stop"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FLINK_SQL_DISABLED"));
    }
}
