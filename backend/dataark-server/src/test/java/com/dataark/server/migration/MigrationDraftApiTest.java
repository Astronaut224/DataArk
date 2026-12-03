package com.dataark.server.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 迁移向导闭环：用人工修正后的映射重算草稿（V0.3.0）。
 *
 * <p>核心断言不是"接口返回 200"，而是：
 * <ul>
 *   <li>草稿里的目标表真的被写进去了（否则前端"改完就能建任务"是假的）；</li>
 *   <li>{@code migratable} 随修正收敛为 true；</li>
 *   <li><b>原始 report 完全不变</b>——人工修改只影响草稿，不能篡改解析事实。</li>
 * </ul>
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class MigrationDraftApiTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    /** 带 TableOutput 的 KTR：解析产出真实的表映射（没有 TableOutput 时分析器产不出任何表）。 */
    private static final String KTR_WITH_SINK = """
            <?xml version="1.0" encoding="UTF-8"?>
            <transformation>
              <name>draft_fix_me</name>
              <connection>
                <name>mysql_src</name><type>MYSQL</type>
                <server>10.0.0.5</server><port>3306</port><database>demo</database>
              </connection>
              <steps>
                <step><name>读订单</name><type>TableInput</type><connection>mysql_src</connection>
                  <sql>SELECT id, order_no FROM demo.orders</sql></step>
                <step><name>写目标</name><type>TableOutput</type><table>ods.orders</table>
                  <field><column_name>id</column_name><stream_name>id</stream_name></field>
                  <field><column_name>order_no</column_name><stream_name>order_no</stream_name></field>
                </step>
              </steps>
            </transformation>
            """;

    @Test
    @DisplayName("补齐目标表后草稿被重算，migratable 收敛为 true，且原始 report 不被改写")
    void updateDraftFillsSinkAndRecomputesMigratable() throws Exception {
        String id = upload();
        JsonNode before = getView(id);
        String reportBefore = before.path("report").toString();
        assertThat(before.path("draft").path("tables").isArray()).isTrue();
        assertThat(before.path("draft").path("tables").size()).isGreaterThan(0);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("tables", List.of(Map.of(
                "sourceTable", "demo.orders",
                "sinkTable", "ods.orders_fixed",
                "columns", List.of(
                        Map.of("sourceColumn", "id", "sinkColumn", "id"),
                        Map.of("sourceColumn", "order_no", "sinkColumn", "order_no")))));

        MvcResult result = mockMvc.perform(post("/api/v1/migrations/" + id + "/draft")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.draft.tables[0].sinkTable").value("ods.orders_fixed"))
                .andExpect(jsonPath("$.data.draft.tables[0].needsManualFix").value(false))
                .andExpect(jsonPath("$.data.draft.tables[0].columns.length()").value(2))
                .andExpect(jsonPath("$.data.migratable").value(true))
                .andReturn();

        JsonNode after = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
        // 原始解析结果是事实记录：人工修正只能改草稿
        assertThat(after.path("report").toString()).as("report 不应被改写").isEqualTo(reportBefore);
        // 再查一次确认真的落库，而不是只在响应里拼出来的
        assertThat(getView(id).path("draft").path("tables").get(0).path("sinkTable").asText())
                .isEqualTo("ods.orders_fixed");
    }

    @Test
    @DisplayName("目标表留空时仍标记为需人工处理，migratable 保持 false")
    void blankSinkKeepsManualFix() throws Exception {
        String id = upload();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("tables", List.of(Map.of(
                "sourceTable", "demo.orders",
                "sinkTable", "   ",
                "columns", List.of(Map.of("sourceColumn", "id", "sinkColumn", "id")))));

        mockMvc.perform(post("/api/v1/migrations/" + id + "/draft")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.draft.tables[0].needsManualFix").value(true))
                .andExpect(jsonPath("$.data.migratable").value(false));
    }

    @Test
    @DisplayName("没有任何列映射时也要标为需人工处理（空映射建任务必然失败）")
    void emptyColumnsKeepManualFix() throws Exception {
        String id = upload();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("tables", List.of(Map.of(
                "sourceTable", "demo.orders",
                "sinkTable", "ods.orders",
                "columns", List.of())));

        mockMvc.perform(post("/api/v1/migrations/" + id + "/draft")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.draft.tables[0].needsManualFix").value(true));
    }

    @Test
    @DisplayName("记录不存在返回 404，空表清单返回 400")
    void invalidRequests() throws Exception {
        mockMvc.perform(post("/api/v1/migrations/mig_nope/draft")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tables\":[{\"sourceTable\":\"a\",\"sinkTable\":\"b\"}]}"))
                .andExpect(status().isNotFound());

        String id = upload();
        mockMvc.perform(post("/api/v1/migrations/" + id + "/draft")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tables\":[]}"))
                .andExpect(status().isBadRequest());
    }

    // ---------------------------------------------------------------- helpers

    private String upload() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "fixme.ktr",
                "application/octet-stream", KTR_WITH_SINK.getBytes(StandardCharsets.UTF_8));
        MvcResult result = mockMvc.perform(multipart("/api/v1/migrations").file(file))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").get(0).path("id").asText();
    }

    private JsonNode getView(String id) throws Exception {
        MvcResult result = mockMvc.perform(
                        org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                                .get("/api/v1/migrations/" + id))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
    }
}
