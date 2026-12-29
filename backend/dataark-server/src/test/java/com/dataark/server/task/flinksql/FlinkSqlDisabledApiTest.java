package com.dataark.server.task.flinksql;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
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
}
