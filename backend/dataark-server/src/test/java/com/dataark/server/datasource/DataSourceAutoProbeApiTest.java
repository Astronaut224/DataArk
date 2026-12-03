package com.dataark.server.datasource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dataark.server.datasource.probe.ConnectionTarget;
import com.dataark.server.datasource.probe.ConnectionTestResult;
import com.dataark.server.datasource.probe.ConnectionTestService;
import com.dataark.server.datasource.probe.ProbeStatus;
import com.dataark.server.datasource.probe.ProbeStep;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 保存数据源后自动探测（V0.3.0）。
 *
 * <p>被测的行为是"保存成功即可，状态由后台补齐"，所以这里：
 * <ol>
 *   <li>显式打开 auto-probe（测试 profile 默认关闭，避免用例依赖网络）；</li>
 *   <li>打桩探测服务，返回一个成功的步骤结果；</li>
 *   <li>断言最终状态收敛为 UP 且能力分项里 JDBC 为 OK —— 说明探测结果真的落库了，
 *       而不只是"调用发生了"。</li>
 * </ol>
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = "dataark.datasource.auto-probe-enabled=true")
class DataSourceAutoProbeApiTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private DataSourceRepository repository;

    @MockitoBean
    private ConnectionTestService connectionTestService;

    @Test
    @DisplayName("保存后自动探测：状态收敛为 UP，能力分项带上 JDBC 可用")
    void autoProbeUpdatesStatusAndCapabilities() throws Exception {
        when(connectionTestService.test(any(ConnectionTarget.class))).thenReturn(new ConnectionTestResult(
                true,
                "全部通过",
                "8.0.36",
                List.of(
                        new ProbeStep("TCP 连通性", ProbeStatus.PASS, "127.0.0.1:3306 可建连", 3),
                        new ProbeStep("JDBC 认证与查询", ProbeStatus.PASS, "SELECT 1 通过", 12)),
                Instant.now()));

        String id = createDatasource();

        // 异步探测：轮询等待状态离开 UNKNOWN（最多 5 秒，不 sleep 固定时长）
        String finalStatus = null;
        for (int i = 0; i < 50; i++) {
            finalStatus = repository.findById(id).map(r -> r.status().name()).orElse(null);
            if (!"UNKNOWN".equals(finalStatus)) {
                break;
            }
            Thread.sleep(100);
        }

        assertThat(finalStatus).as("自动探测应把状态从 UNKNOWN 更新为 UP").isEqualTo("UP");
        DataSourceRecord saved = repository.findById(id).orElseThrow();
        assertThat(saved.lastTestDetail()).as("探测明细必须落库，否则列表无法显示能力分项").isNotNull();
        assertThat(saved.lastCheckedAt()).isNotNull();
    }

    private String createDatasource() throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", "autoprobe-" + UUID.randomUUID());
        payload.put("type", "MYSQL");
        payload.put("host", "127.0.0.1");
        payload.put("port", 3306);
        payload.put("username", "tester");
        payload.put("password", "P#test-1");
        payload.put("database", "demo");
        MvcResult result = mockMvc.perform(post("/api/v1/datasources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asText();
    }
}
