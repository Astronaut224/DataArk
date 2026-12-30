package com.dataark.server.task;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.when;

import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.api.ErrorCodes;
import com.dataark.server.datasource.DataSourceRecord;
import com.dataark.server.datasource.DataSourceRepository;
import com.dataark.server.datasource.DataSourceStatus;
import com.dataark.server.datasource.DataSourceType;
import com.dataark.server.metadata.ColumnInfo;
import com.dataark.server.metadata.DorisKeyModel;
import com.dataark.server.metadata.IndexInfo;
import com.dataark.server.metadata.MetadataService;
import com.dataark.server.metadata.TableSchema;
import com.dataark.server.security.EncryptedSecret;
import com.dataark.server.task.dto.ColumnMappingRequest;
import com.dataark.server.task.dto.SaveTaskRequest;
import com.dataark.server.task.dto.TableRouteRequest;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/** 严格模式（allow-shared-write=false）下，CDC/ETL 仍不能绕过 Flink SQL 目标独占声明。 */
@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = "dataark.task.allow-shared-write=false")
class CrossChannelStrictModeApiTest {

    @Autowired
    private TaskService taskService;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private MetadataService metadataService;
    @MockitoBean
    private DataSourceRepository dataSourceRepository;

    private static ColumnInfo column(String name, String type, boolean nullable, String key, int position) {
        return new ColumnInfo(name, type, nullable, null, key, null, position);
    }

    private static TableSchema mysqlSchema(String table, List<ColumnInfo> columns, List<String> pk) {
        return new TableSchema("demo", table, "BASE TABLE", null, "InnoDB", columns,
                List.of(new IndexInfo("PRIMARY", true, pk)), null, null, false);
    }

    private static TableSchema dorisSchema() {
        return new TableSchema("demo", "order_wide", "BASE TABLE", null, "Doris", List.of(
                column("order_id", "int", false, null, 1),
                column("customer_id", "int", false, null, 2),
                column("amount", "decimal(12,2)", false, null, 3),
                column("customer_name", "varchar(64)", false, null, 4),
                column("status", "varchar(16)", true, null, 5)),
                List.of(), new DorisKeyModel("UNIQUE", List.of("order_id"), List.of("order_id"),
                1, 1, true, false), null, false);
    }

    private static DataSourceRecord record(String id, DataSourceType type, int port, Integer httpPort) {
        return new DataSourceRecord(id, id, type,
                type == DataSourceType.MYSQL ? "mysql.local" : "doris.local",
                port, httpPort, "demo", "ark", DataSourceStatus.UP, Instant.now(), 1, null,
                Instant.now(), Instant.now(), null, null);
    }

    @BeforeEach
    void setUp() {
        jdbcTemplate.update("DELETE FROM flink_sql_target_claim");
        jdbcTemplate.update("DELETE FROM flink_sql_task_version");
        jdbcTemplate.update("DELETE FROM flink_sql_task");
        jdbcTemplate.update("DELETE FROM sync_task_run");
        jdbcTemplate.update("DELETE FROM sync_task_version");
        jdbcTemplate.update("DELETE FROM sync_task");
        jdbcTemplate.update("DELETE FROM sync_datasource WHERE id IN ('src', 'sink')");
        String now = Instant.now().toString();
        jdbcTemplate.update("""
                INSERT INTO sync_datasource (id, name, type, host, port, http_port, database_name,
                                              username, status, config_version, created_at, updated_at)
                VALUES ('src', 'test-src', 'MYSQL', 'mysql.local', 3306, NULL, 'demo', 'ark',
                        'UP', 1, ?, ?)
                """, now, now);
        jdbcTemplate.update("""
                INSERT INTO sync_datasource (id, name, type, host, port, http_port, database_name,
                                              username, status, config_version, created_at, updated_at)
                VALUES ('sink', 'test-sink', 'DORIS', 'doris.local', 9030, 8030, 'demo', 'ark',
                        'UP', 1, ?, ?)
                """, now, now);

        when(dataSourceRepository.findById("src"))
                .thenReturn(Optional.of(record("src", DataSourceType.MYSQL, 3306, null)));
        when(dataSourceRepository.findById("sink"))
                .thenReturn(Optional.of(record("sink", DataSourceType.DORIS, 9030, 8030)));
        when(dataSourceRepository.findSecret("src"))
                .thenReturn(Optional.of(new EncryptedSecret("ct-src", "nonce-src", "key1")));
        when(dataSourceRepository.findSecret("sink"))
                .thenReturn(Optional.of(new EncryptedSecret("ct-sink", "nonce-sink", "key1")));
        when(metadataService.readTable(org.mockito.ArgumentMatchers.eq("src"),
                org.mockito.ArgumentMatchers.eq("orders"))).thenReturn(mysqlSchema("orders", List.of(
                column("id", "int", false, "PRI", 1),
                column("customer_id", "int", false, null, 2),
                column("amount", "decimal(10,2)", false, null, 3),
                column("status", "varchar(16)", true, null, 4)), List.of("id")));
        when(metadataService.readTable(org.mockito.ArgumentMatchers.eq("sink"),
                org.mockito.ArgumentMatchers.eq("order_wide"))).thenReturn(dorisSchema());
    }

    @Test
    @DisplayName("严格模式不能绕过 Flink SQL 独占声明：CDC 保存仍返回目标冲突")
    void strictModeStillRejectsFlinkSqlClaim() {
        Instant now = Instant.now();
        jdbcTemplate.update("""
                INSERT INTO flink_sql_task (id, name, description, source_datasource_id,
                    sink_datasource_id, current_version, left_server_id, right_server_id,
                    created_by, created_at, updated_at)
                VALUES ('fsql_strict', 'Flink 严格模式对照', NULL, 'src', 'sink', 1,
                        '32000-32004', '32005-32009', 'tester', ?, ?)
                """, now.toString(), now.toString());
        jdbcTemplate.update("""
                INSERT INTO flink_sql_target_claim (sink_datasource_id, target_table, task_id,
                    task_version, created_at, updated_at)
                VALUES ('sink', 'demo.order_wide', 'fsql_strict', 1, ?, ?)
                """, now.toString(), now.toString());
        TableRouteRequest route = new TableRouteRequest("demo.orders", "demo.order_wide", List.of(
                new ColumnMappingRequest("id", "order_id"),
                new ColumnMappingRequest("customer_id", "customer_id"),
                new ColumnMappingRequest("amount", "amount"),
                new ColumnMappingRequest("status", "status")));
        SaveTaskRequest request = new SaveTaskRequest("CDC 严格模式目标", "跨通道严格模式", "src",
                "sink", List.of(route), 1, "lenient", null, null, false, true);

        ApiException error = catchThrowableOfType(() -> taskService.create(request),
                ApiException.class);

        assertThat(error.code()).isEqualTo(ErrorCodes.FLINK_SQL_TARGET_CONFLICT);
        assertThat(error.getMessage()).contains("Flink 严格模式对照");
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(1) FROM sync_task", Integer.class))
                .isZero();
    }
}
