package com.dataark.server.datasource;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * 未配置主密钥时的行为：健康检查仍可用，但保存密码必须明确失败（不允许明文降级）。
 */
@SpringBootTest(properties = "dataark.security.master-key=")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DataSourceWithoutMasterKeyTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    @DisplayName("健康检查不受主密钥缺失影响")
    void healthStillWorks() throws Exception {
        mockMvc.perform(get("/api/v1/health")).andExpect(status().isOk());
    }

    @Test
    @DisplayName("创建数据源返回 MASTER_KEY_MISSING，而不是保存明文密码")
    void createFailsWithMasterKeyMissing() throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", "no-key-" + System.nanoTime());
        payload.put("type", "MYSQL");
        payload.put("host", "127.0.0.1");
        payload.put("port", 3306);
        payload.put("username", "reader");
        payload.put("password", "should-not-be-stored");

        mockMvc.perform(post("/api/v1/datasources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("MASTER_KEY_MISSING"))
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("DATAARK_MASTER_KEY")));
    }
}
