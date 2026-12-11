package com.dataark.server.task.run;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.dataark.engine.flink.ClusterOverview;
import com.dataark.engine.flink.FlinkRestClient;
import com.dataark.server.task.engine.CdcEngineClient;
import com.dataark.server.testsupport.TestServerIds;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * S1 安全网：JM Metaspace 余量不足时**拒绝新提交**（而不是等 JVM OOM）。
 *
 * <p>为什么这条值得单独一个测试类：它默认是**关闭**的（{@code 0}），
 * 而这里要验证"打开之后"的行为，属性不同 —— 放在既有类里会污染默认语义。
 *
 * <p>为什么必须拒绝而不是排队：余量只会随提交次数减少，等下去不会变好；
 * 而让 JVM 在任意时刻 OOM 会**连带杀掉正在正常同步的任务**，那是更大的损失。
 */
@SpringBootTest(properties = {
        "dataark.engine.min-jm-metaspace-headroom-mb=256",
        "dataark.engine.queue-enabled=true"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class JmMetaspaceAdmissionTest {

    private static final String JOB_ID = "e".repeat(32);
    private static final long MB = 1024L * 1024L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private CdcEngineClient engineClient;

    @BeforeEach
    void stubEngine() {
        when(engineClient.configured()).thenReturn(true);
        when(engineClient.clusterOverview())
                .thenReturn(new ClusterOverview(4, 8, 8, 0, "1.20.1"));
        when(engineClient.submit(any(Path.class), any()))
                .thenReturn(new CdcEngineClient.SubmittedJob(JOB_ID, "submitted"));
    }

    private String createTask() throws Exception {
        String sourceId = "";
        String sinkId = "";
        // 先建两个数据源（任务对它们有外键）
        sourceId = datasource("MYSQL", 3306);
        sinkId = datasource("DORIS", 9030);

        Map<String, Object> table = new LinkedHashMap<>();
        table.put("sourceTable", "demo.orders");
        table.put("sinkTable", "ods.orders");
        table.put("columns", List.of(Map.of("sourceColumn", "id", "sinkColumn", "id")));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", "jm-ms-" + UUID.randomUUID());
        payload.put("sourceDatasourceId", sourceId);
        payload.put("sinkDatasourceId", sinkId);
        payload.put("parallelism", 1);
        payload.put("serverId", TestServerIds.next());
        payload.put("sharedTableWriteAcknowledged", true);
        payload.put("tables", List.of(table));
        MvcResult result = mockMvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andReturn();
        String body = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).as("创建任务失败: %s", body).isEqualTo(201);
        return objectMapper.readTree(body).path("data").path("id").asText();
    }

    private String datasource(String type, int port) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", type.toLowerCase() + "-" + UUID.randomUUID());
        payload.put("type", type);
        payload.put("host", "127.0.0.1");
        payload.put("port", port);
        payload.put("database", type.equals("MYSQL") ? "demo" : "ods");
        payload.put("username", "u");
        payload.put("password", "p");
        if (type.equals("DORIS")) {
            payload.put("httpPort", 8030);
        }
        MvcResult result = mockMvc.perform(post("/api/v1/datasources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andReturn();
        String body = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).as("建数据源失败: %s", body).isEqualTo(201);
        return objectMapper.readTree(body).path("data").path("id").asText();
    }

    @Test
    @DisplayName("余量不足 → 409，且说明这是安全网而非修复、给出三条处置")
    void rejectsWhenHeadroomBelowThreshold() throws Exception {
        // 已用 500 / 上限 640 → 余量 140 MiB < 256 MiB
        when(engineClient.jobManagerMetaspace()).thenReturn(java.util.Optional.of(
                new FlinkRestClient.MetaspaceUsage(500 * MB, 640 * MB)));

        String taskId = createTask();
        MvcResult result = mockMvc.perform(post("/api/v1/tasks/" + taskId + "/submit"))
                .andReturn();
        String body = result.getResponse().getContentAsString();

        assertThat(result.getResponse().getStatus()).as(body).isEqualTo(409);
        assertThat(body)
                .as("必须说清数字，否则用户不知道离崩溃还有多远")
                .contains("Metaspace 余量不足")
                .contains("140");
        assertThat(body)
                .as("必须说清这不是修复，否则会被当成问题已解决")
                .contains("安全网");
        assertThat(body)
                .as("必须给出可执行的处置")
                .contains("重启 JobManager");
    }

    @Test
    @DisplayName("余量充足 → 正常提交")
    void submitsWhenHeadroomSufficient() throws Exception {
        // 已用 100 / 上限 640 → 余量 540 MiB ≥ 256 MiB
        when(engineClient.jobManagerMetaspace()).thenReturn(java.util.Optional.of(
                new FlinkRestClient.MetaspaceUsage(100 * MB, 640 * MB)));

        String taskId = createTask();
        MvcResult result = mockMvc.perform(post("/api/v1/tasks/" + taskId + "/submit"))
                .andReturn();

        assertThat(result.getResponse().getStatus())
                .as(result.getResponse().getContentAsString()).isEqualTo(201);
    }

    @Test
    @DisplayName("取不到指标 → 不拦截（一次 REST 抖动不该停掉整条流水线）")
    void doesNotBlockWhenMetricsUnavailable() throws Exception {
        when(engineClient.jobManagerMetaspace()).thenReturn(java.util.Optional.empty());

        String taskId = createTask();
        MvcResult result = mockMvc.perform(post("/api/v1/tasks/" + taskId + "/submit"))
                .andReturn();

        assertThat(result.getResponse().getStatus())
                .as(result.getResponse().getContentAsString()).isEqualTo(201);
    }
}
