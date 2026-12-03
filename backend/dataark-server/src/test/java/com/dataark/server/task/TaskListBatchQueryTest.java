package com.dataark.server.task;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * 任务列表批量查询的**真实数据库**验证（B08）。
 *
 * <p>分工：
 * <ul>
 *   <li>「查询数不随任务数增长」由 {@link TaskListNPlusOneTest} 用调用形状证明；</li>
 *   <li>本类证明批量改造后**内容仍正确**——尤其当前版本必须取到 {@code current_version}
 *       指向的那一版（join 条件写错会取到 v1，而列表显示 v1 是"看起来正常"的错误）。</li>
 * </ul>
 *
 * <p>踩过的坑：第一版想用"数 JdbcTemplate 语句数"来证明次数恒定，
 * 但替换 bean 的注入优先级没生效，计数永远是 0，断言"30 个与 120 个相等"就变成了
 * 0 == 0 的假通过。加了自检（断言一次 update 应计到 1）才发现，于是改成分工方案。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TaskListBatchQueryTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void clean() {
        jdbcTemplate.update("DELETE FROM sync_task_version WHERE task_id LIKE 'task_b08%'");
        jdbcTemplate.update("DELETE FROM sync_task WHERE id LIKE 'task_b08%'");
        jdbcTemplate.update("DELETE FROM sync_datasource WHERE id LIKE 'ds_b08%'");
    }

    @Test
    @DisplayName("B08：批量取回后列表内容正确（当前版本、源/目标数据源都对得上）")
    void listContentStillCorrect() throws Exception {
        insertDatasources();
        insertTasks(3);

        String body = mockMvc.perform(get("/api/v1/tasks"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(body).contains("task_b08_0").contains("task_b08_1").contains("task_b08_2");
        assertThat(body).contains("源库B08").contains("目标库B08");
        // current_version=2 → 必须取到 v2 的 checksum，而不是 v1
        assertThat(body).contains("\"currentVersion\":2");
        assertThat(body).doesNotContain("checksum-1");
    }

    @Test
    @DisplayName("B08：120 个任务也能正常返回（批量 IN 分批，不触发 SQLite 变量上限）")
    void handlesManyTasks() throws Exception {
        insertDatasources();
        insertTasks(120);

        String body = mockMvc.perform(get("/api/v1/tasks"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        // 120 个任务全部在结果里（没有因为批量查询丢行）
        assertThat(body).contains("task_b08_0").contains("task_b08_119");
        assertThat(countOccurrences(body, "\"id\":\"task_b08_")).isGreaterThanOrEqualTo(120);
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        int index = text.indexOf(needle);
        while (index >= 0) {
            count++;
            index = text.indexOf(needle, index + needle.length());
        }
        return count;
    }

    private void insertDatasources() {
        for (String id : List.of("ds_b08_src", "ds_b08_sink")) {
            boolean source = id.endsWith("src");
            jdbcTemplate.update("""
                            INSERT OR REPLACE INTO sync_datasource
                                (id, name, type, host, port, http_port, database_name, username,
                                 status, config_version, description, created_at, updated_at)
                            VALUES (?, ?, ?, '127.0.0.1', ?, NULL, 'demo', 'reader',
                                    'UP', 1, NULL, ?, ?)
                            """,
                    id, source ? "源库B08" : "目标库B08", source ? "MYSQL" : "DORIS",
                    source ? 3306 : 9030,
                    Instant.now().toString(), Instant.now().toString());
        }
    }

    private void insertTasks(int count) {
        for (int i = 0; i < count; i++) {
            String taskId = "task_b08_" + i;
            String now = Instant.now().toString();
            jdbcTemplate.update("""
                            INSERT OR REPLACE INTO sync_task
                                (id, name, description, source_datasource_id, sink_datasource_id,
                                 status, current_version, parallelism, schema_change_behavior,
                                 created_at, updated_at)
                            VALUES (?, ?, NULL, 'ds_b08_src', 'ds_b08_sink', 'ENABLED', 2, 1,
                                    'lenient', ?, ?)
                            """,
                    taskId, "B08 任务 " + i, now, now);
            for (int version = 1; version <= 2; version++) {
                jdbcTemplate.update("""
                                INSERT OR REPLACE INTO sync_task_version
                                    (id, task_id, version, spec_json, checksum, yaml_preview,
                                     created_at, created_by)
                                VALUES (?, ?, ?, ?, ?, NULL, ?, 'test')
                                """,
                        taskId + "_v" + version, taskId, version,
                        "{\"sourceDatasourceId\":\"ds_b08_src\",\"sinkDatasourceId\":\"ds_b08_sink\",\"sourceTables\":[\"demo.t\"],\"routes\":[{\"sourceTable\":\"demo.t\",\"sinkTable\":\"ods.t\",\"columns\":[{\"sourceColumn\":\"id\",\"sinkColumn\":\"id\"}]}],\"parallelism\":1,\"schemaChangeBehavior\":\"lenient\",\"serverId\":\"5400\"}",
                        "checksum-" + version, now);
            }
        }
    }
}
