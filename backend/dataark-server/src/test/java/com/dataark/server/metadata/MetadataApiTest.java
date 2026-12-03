package com.dataark.server.metadata;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dataark.server.datasource.DataSourceStatus;
import com.dataark.server.datasource.DataSourceType;
import com.dataark.server.datasource.DataSourceRepository;
import com.dataark.server.datasource.DataSourceRecord;
import com.fasterxml.jackson.databind.JsonNode;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 元数据接口测试：读取器被 mock（真实 SQL 由人工 E2E 验证），
 * 重点验证路由、参数校验、数据源解析（含无库名/无密码/不存在）与响应结构。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class MetadataApiTest {

    private static final String PASSWORD = "Meta#Pwd-2026";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private DataSourceRepository repository;

    @MockitoBean
    private MetadataReader metadataReader;

    @Test
    @DisplayName("表列表：返回读取器结果并使用数据源配置的库名")
    void listsTables() throws Exception {
        String id = createDatasource("meta-mysql-" + UUID.randomUUID(), "demo", true);
        given(metadataReader.listTables(any())).willReturn(List.of(
                new TableInfo("orders", "BASE TABLE", "订单", 120L),
                new TableInfo("order_view", "VIEW", null, null)));

        mockMvc.perform(get("/api/v1/datasources/" + id + "/tables"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.data[0].name").value("orders"))
                .andExpect(jsonPath("$.data[0].type").value("BASE TABLE"))
                .andExpect(jsonPath("$.data[0].estimatedRows").value(120))
                .andExpect(jsonPath("$.data[1].type").value("VIEW"));
    }

    @Test
    @DisplayName("表结构：返回列/索引，Doris 的 Key 模型字段可为空")
    void readsTableSchema() throws Exception {
        String id = createDatasource("meta-mysql-" + UUID.randomUUID(), "demo", true);
        given(metadataReader.readTable(any(), eq("orders"))).willReturn(new TableSchema(
                "demo", "orders", "BASE TABLE", "订单", "InnoDB",
                List.of(
                        new ColumnInfo("id", "bigint", false, null, "PRI", "主键", 1),
                        new ColumnInfo("amount", "decimal(10,2)", true, "0.00", "", "金额", 2)),
                List.of(new IndexInfo("PRIMARY", true, List.of("id"))),
                null,
                null,
                false));

        mockMvc.perform(get("/api/v1/datasources/" + id + "/schema").param("table", "orders"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.database").value("demo"))
                .andExpect(jsonPath("$.data.table").value("orders"))
                .andExpect(jsonPath("$.data.columns[0].name").value("id"))
                .andExpect(jsonPath("$.data.columns[0].columnKey").value("PRI"))
                .andExpect(jsonPath("$.data.columns[1].dataType").value("decimal(10,2)"))
                .andExpect(jsonPath("$.data.indexes[0].name").value("PRIMARY"))
                .andExpect(jsonPath("$.data.indexes[0].unique").value(true))
                .andExpect(jsonPath("$.data.keyModel").doesNotExist());
    }

    @Test
    @DisplayName("数据源未配置库名时返回 400，不猜测默认库")
    void rejectsDatasourceWithoutDatabase() throws Exception {
        String id = createDatasource("meta-nodb-" + UUID.randomUUID(), null, true);

        mockMvc.perform(get("/api/v1/datasources/" + id + "/tables"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("未配置库名")));
    }

    @Test
    @DisplayName("非法表名（注入尝试）被拒绝")
    void rejectsUnsafeTableName() throws Exception {
        String id = createDatasource("meta-mysql-" + UUID.randomUUID(), "demo", true);

        mockMvc.perform(get("/api/v1/datasources/" + id + "/schema").param("table", "orders; DROP TABLE x"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
        mockMvc.perform(get("/api/v1/datasources/" + id + "/schema").param("table", "orders`"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("未知数据源返回 404")
    void rejectsUnknownDatasource() throws Exception {
        mockMvc.perform(get("/api/v1/datasources/ds_missing_" + UUID.randomUUID() + "/tables"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    @Test
    @DisplayName("数据源未保存密码时返回 400，不尝试空密码连接")
    void rejectsDatasourceWithoutSecret() throws Exception {
        String id = "ds_nosecret_" + UUID.randomUUID();
        Instant now = Instant.now();
        repository.insert(new DataSourceRecord(
                id, "no-secret-" + UUID.randomUUID(), DataSourceType.MYSQL, "127.0.0.1", 3306, null, "demo",
                "reader", DataSourceStatus.UNKNOWN, null, 1, null, now, now, null, null));

        mockMvc.perform(get("/api/v1/datasources/" + id + "/tables"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("尚未保存密码")));
    }

    private String createDatasource(String name, String database, boolean withPassword) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("type", "MYSQL");
        payload.put("host", "127.0.0.1");
        payload.put("port", 3306);
        if (database != null) {
            payload.put("database", database);
        }
        payload.put("username", "reader");
        if (withPassword) {
            payload.put("password", PASSWORD);
        }

        MvcResult result = mockMvc.perform(post("/api/v1/datasources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        return body.get("data").get("id").asText();
    }
}
