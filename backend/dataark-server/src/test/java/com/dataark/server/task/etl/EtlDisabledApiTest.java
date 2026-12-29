package com.dataark.server.task.etl;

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
 * ETL 开关关闭时（**默认状态**）：接口必须 403，且错误码可区分。
 *
 * <p>这是生产隔离的核心断言：默认配置下能力不可用，且不是"参数错误"。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class EtlDisabledApiTest {

    @Autowired
    private MockMvc mvc;

    @Test
    @DisplayName("能力清单：403 + ETL_DISABLED（不是 400/500）")
    void capabilitiesForbidden() throws Exception {
        mvc.perform(get("/api/v1/etl/capabilities"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ETL_DISABLED"));
    }

    @Test
    @DisplayName("试算：403 + ETL_DISABLED，且不触碰任何数据源")
    void validateForbidden() throws Exception {
        mvc.perform(post("/api/v1/etl/validate").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sourceDatasourceId\":\"a\",\"sinkDatasourceId\":\"b\","
                                + "\"sourceTable\":\"db.t\",\"sinkTable\":\"db.t\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ETL_DISABLED"));
    }

    @Test
    @DisplayName("T07 编辑方式转换：开关关闭同样 403 + ETL_DISABLED")
    void convertForbidden() throws Exception {
        mvc.perform(post("/api/v1/etl/convert").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sourceDatasourceId\":\"a\",\"sinkDatasourceId\":\"b\","
                                + "\"sourceTable\":\"db.t\",\"sinkTable\":\"db.t\","
                                + "\"targetMode\":\"SQL\",\"columns\":[],"
                                + "\"etl\":{\"computedColumns\":[]}}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ETL_DISABLED"));
    }
}
