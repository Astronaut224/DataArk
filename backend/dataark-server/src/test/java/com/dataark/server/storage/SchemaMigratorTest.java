package com.dataark.server.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dataark.server.storage.SchemaMigrator.MigrationScript;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SchemaMigratorTest {

    @TempDir
    Path tempDir;

    /** 记录创建的连接池，测试结束必须关闭（Windows 下未关闭会锁住临时目录导致 @TempDir 清理失败）。 */
    private final List<HikariDataSource> pools = new ArrayList<>();

    private DataSource newDataSource() {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:sqlite:" + tempDir.resolve("migrator-test.db"));
        config.setDriverClassName("org.sqlite.JDBC");
        config.setMaximumPoolSize(1);
        HikariDataSource dataSource = new HikariDataSource(config);
        pools.add(dataSource);
        return dataSource;
    }

    @AfterEach
    void closePools() {
        pools.forEach(HikariDataSource::close);
        pools.clear();
    }

    @Test
    @DisplayName("首次执行应用 V001 并写入历史；重复执行幂等")
    void appliesMigrationAndIsIdempotent() throws Exception {
        DataSource dataSource = newDataSource();

        new SchemaMigrator(dataSource).migrate();
        new SchemaMigrator(dataSource).migrate();

        try (Connection connection = dataSource.getConnection()) {
            assertThat(tableExists(connection, "sync_datasource")).isTrue();
            assertThat(tableExists(connection, "sync_datasource_secret")).isTrue();
            assertThat(tableExists(connection, "sync_audit_log")).isTrue();
            assertThat(tableExists(connection, "sync_task")).isTrue();
            assertThat(tableExists(connection, "sync_task_version")).isTrue();
            assertThat(tableExists(connection, "sync_task_run")).isTrue();
            assertThat(tableExists(connection, "sync_backfill_job")).isTrue();
            assertThat(tableExists(connection, "sync_backfill_shard")).isTrue();
            assertThat(tableExists(connection, "sync_reconcile_job")).isTrue();
            assertThat(tableExists(connection, "sync_reconcile_diff")).isTrue();
            assertThat(tableExists(connection, "sync_migration")).isTrue();
            // B04：升级切换的表与「双跑例外」索引——只查版本号发现不了建错名字
            assertThat(tableExists(connection, "sync_task_switchover")).isTrue();
            assertThat(indexExists(connection, "ux_sync_task_switchover_active")).isTrue();
            assertThat(indexExists(connection, "ux_sync_task_run_switchover")).isTrue();
            // B29：修复表与「同任务仅一条待确认」的部分唯一索引
            assertThat(tableExists(connection, "sync_repair_job")).isTrue();
            assertThat(indexExists(connection, "ux_sync_repair_job_pending")).isTrue();
            // B11：审计查询依赖这三个索引；迁移里写错名字或漏建时，只查版本号是不会发现的
            assertThat(indexExists(connection, "ix_sync_audit_log_created")).isTrue();
            assertThat(indexExists(connection, "ix_sync_audit_log_actor")).isTrue();
            assertThat(indexExists(connection, "ix_sync_audit_log_action")).isTrue();
            assertThat(indexExists(connection, "ix_sync_audit_log_object")).isTrue();
            // ADR-0041：引擎准入策略的运行时覆盖表
            assertThat(tableExists(connection, "engine_setting")).isTrue();
            // V0.3.1：checkpoint 状态快照表（独立表，不塞进 sync_task_run）
            assertThat(tableExists(connection, "sync_run_checkpoint")).isTrue();
            // B69 / ADR-0057：作业从 Flink 消失的标记（恢复候选的依据）
            assertThat(tableExists(connection, "sync_run_lost")).isTrue();
            // B69-A2：恢复会话与明细
            assertThat(tableExists(connection, "sync_recovery_job")).isTrue();
            assertThat(tableExists(connection, "sync_recovery_item")).isTrue();
            // SSO（V033）：账号上的"是否允许免登"与"账号来源"两列。
            // 只查版本号发现不了 ADD COLUMN 写错名字——那样 SSO 会在运行期才炸。
            assertThat(columnExists(connection, "sync_user", "sso_login_allowed")).isTrue();
            assertThat(columnExists(connection, "sync_user", "source")).isTrue();
            // SSO 配置面（V034）：界面保存的单行配置
            assertThat(tableExists(connection, "sso_setting")).isTrue();
            // P3（V035）：补数作业的 ETL 绑定（不可变快照）
            assertThat(tableExists(connection, "sync_backfill_job_etl")).isTrue();
            // GL7（V036）：ETL 发布决策与"混合口径"状态（规则变更必须显式选择存量处理策略）
            assertThat(tableExists(connection, "sync_task_etl_publish")).isTrue();
            assertThat(tableExists(connection, "sync_task_etl_state")).isTrue();
            // S1 方案 A（V037）：每作业专属集群实例台账（重启后识别/回收的唯一权威）
            assertThat(tableExists(connection, "engine_cluster_instance")).isTrue();
            // R3-T02（V038）：Flink SQL 独立任务/不可变版本
            assertThat(tableExists(connection, "flink_sql_task")).isTrue();
            assertThat(tableExists(connection, "flink_sql_task_version")).isTrue();
            // R3-T03（V039）：Flink SQL 独立运行记录（无 QUEUED，部分唯一索引保证单活跃运行）
            assertThat(tableExists(connection, "flink_sql_run")).isTrue();
            // ADR-0066（V040）：运维中心运行时功能开关的库覆盖表
            assertThat(tableExists(connection, "feature_switch")).isTrue();
            // R3-R01（V041）：Flink SQL 停止超时从运行自身的停止请求时间起算
            assertThat(columnExists(connection, "flink_sql_run", "stop_requested_at")).isTrue();
            // R3-R04（V042）：Flink SQL 目标写入声明（目标数据源 + 库.表 唯一）
            assertThat(tableExists(connection, "flink_sql_target_claim")).isTrue();
            assertThat(indexExists(connection, "ix_flink_sql_target_claim_task")).isTrue();
            // 新增迁移时必须同步更新这两行：数字与版本号就是"迁移集合"的指纹，
            // 忘记改会立刻在这里失败，避免"迁移没被打进包"这类静默问题。
            assertThat(count(connection, "SELECT COUNT(1) FROM sync_schema_history")).isEqualTo(42);
            assertThat(queryVersion(connection)).isEqualTo("042");
        }
    }

    @Test
    @DisplayName("已执行脚本被修改（校验和变化）时启动失败")
    void detectsChecksumMismatch() throws Exception {
        DataSource dataSource = newDataSource();
        new SchemaMigrator(dataSource).migrate();

        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE sync_schema_history SET checksum = 'tampered' WHERE version = '001'");
        }

        assertThatThrownBy(() -> new SchemaMigrator(dataSource).migrate())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("校验和不匹配");
    }

    @Test
    @DisplayName("存在更高版本已执行记录时，拒绝补下低版本脚本（防乱序分叉）")
    void rejectsOutOfOrderMigration() throws Exception {
        DataSource dataSource = newDataSource();
        new SchemaMigrator(dataSource).migrate();

        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate("DELETE FROM sync_schema_history");
            statement.executeUpdate(
                    "INSERT INTO sync_schema_history (version, description, checksum, applied_at) "
                            + "VALUES ('999', 'future', 'x', '2026-01-01T00:00:00Z')");
        }

        assertThatThrownBy(() -> new SchemaMigrator(dataSource).migrate())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("乱序");
    }

    @Test
    @DisplayName("语句拆分正确处理引号内分号与行注释")
    void splitsStatementsIgnoringQuotesAndComments() {
        String script = """
                -- 注释里;不应被拆分
                CREATE TABLE t (id TEXT, note TEXT DEFAULT 'a;b');
                INSERT INTO t (note) VALUES ('x;y');
                """;

        List<String> statements = SchemaMigrator.splitStatements(script);

        assertThat(statements).hasSize(2);
        assertThat(statements.get(0)).contains("DEFAULT 'a;b'");
        assertThat(statements.get(1)).contains("'x;y'");
    }

    @Test
    @DisplayName("脚本命名不合法时拒绝启动")
    void rejectsInvalidScriptName() {
        byte[] content = "SELECT 1".getBytes(StandardCharsets.UTF_8);

        assertThatThrownBy(() -> SchemaMigrator.parseScript("001_init.sql", content))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("命名不合法");
        assertThatThrownBy(() -> SchemaMigrator.parseScript("V1__init.sql", content))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("3 位数字");
    }

    @Test
    @DisplayName("解析脚本得到版本、描述与稳定的校验和")
    void parsesScriptMetadata() {
        byte[] content = "CREATE TABLE x (id TEXT);".getBytes(StandardCharsets.UTF_8);

        MigrationScript script = SchemaMigrator.parseScript("V007__add_index.sql", content);

        assertThat(script.version()).as("解析的是文件名里的版本号，与当前迁移数量无关").isEqualTo("007");
        assertThat(script.description()).isEqualTo("add_index");
        assertThat(script.checksum()).hasSize(64);
        assertThat(SchemaMigrator.parseScript("V007__add_index.sql", content).checksum())
                .isEqualTo(script.checksum());
    }

    private static boolean tableExists(Connection connection, String name) throws Exception {
        try (var statement = connection.prepareStatement(
                "SELECT COUNT(1) FROM sqlite_master WHERE type = 'table' AND name = ?")) {
            statement.setString(1, name);
            try (var rs = statement.executeQuery()) {
                return rs.getInt(1) > 0;
            }
        }
    }

    /** 列是否存在（ADD COLUMN 类迁移的指纹：列名写错时只查版本号是发现不了的）。 */
    private static boolean columnExists(Connection connection, String table, String column) throws Exception {
        try (var statement = connection.prepareStatement(
                "SELECT COUNT(1) FROM pragma_table_info(?) WHERE name = ?")) {
            statement.setString(1, table);
            statement.setString(2, column);
            try (var rs = statement.executeQuery()) {
                return rs.getInt(1) > 0;
            }
        }
    }

    private static boolean indexExists(Connection connection, String name) throws Exception {
        try (var statement = connection.prepareStatement(
                "SELECT COUNT(1) FROM sqlite_master WHERE type = 'index' AND name = ?")) {
            statement.setString(1, name);
            try (var rs = statement.executeQuery()) {
                return rs.getInt(1) > 0;
            }
        }
    }

    private static int count(Connection connection, String sql) throws Exception {
        try (Statement statement = connection.createStatement();
                var rs = statement.executeQuery(sql)) {
            return rs.getInt(1);
        }
    }

    private static String queryVersion(Connection connection) throws Exception {
        try (Statement statement = connection.createStatement();
                var rs = statement.executeQuery("SELECT version FROM sync_schema_history ORDER BY version DESC LIMIT 1")) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    @Test
    @DisplayName("拆分器：BEGIN...END 触发器体保持为单条语句（V002 用触发器守护版本不可变）")
    void keepsTriggerBlockAsSingleStatement() {
        String script = """
                CREATE TABLE t (id TEXT);

                CREATE TRIGGER IF NOT EXISTS trg_immutable
                BEFORE UPDATE ON t
                BEGIN
                    SELECT RAISE(ABORT, '不可修改');
                END;

                CREATE INDEX ix_t ON t (id);
                """;

        List<String> statements = SchemaMigrator.splitStatements(script);

        assertThat(statements).hasSize(3);
        assertThat(statements.get(1)).contains("CREATE TRIGGER").contains("RAISE(ABORT");
    }

    @Test
    @DisplayName("拆分器：字符串字面量与注释里的分号不拆语句")
    void ignoresSemicolonsInLiteralsAndComments() {
        String script = """
                -- 这是一行注释; 里面有分号
                INSERT INTO t VALUES ('a;b');
                INSERT INTO t VALUES ('c');
                """;

        List<String> statements = SchemaMigrator.splitStatements(script);

        assertThat(statements).hasSize(2);
        assertThat(statements.get(0)).contains("'a;b'");
    }
}
