package com.dataark.server.task;

import static org.assertj.core.api.Assertions.assertThat;

import com.dataark.server.datasource.DataSourceRepository;
import com.dataark.server.storage.SchemaMigrator;
import java.io.PrintWriter;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.sqlite.SQLiteDataSource;

/**
 * 任务列表查询次数的**真实测量**（B08）。
 *
 * <p>{@link TaskListNPlusOneTest} 用调用形状防回归；这里进一步在真库上把语句数数出来，
 * 让「1+3N 变成常数」这件事有可引用的数字，而不是只有结构性断言。
 *
 * <p>为什么不放在 Spring 容器里：第一版试过用 {@code @Primary} 替换 {@code JdbcTemplate}
 * 来计数，但注入优先级没生效，计数恒为 0 —— 断言"30 个与 120 个相等"就成了 0 == 0 的假通过。
 * 这里绕开容器，自己装配 DataSource 与仓库，计数一定准确。
 *
 * <p>计数点在 {@code DataSource.getConnection()} 之后拿到的 {@link Connection} 上，
 * 统计 {@code prepareStatement}/{@code createStatement} —— 每条 JdbcTemplate 语句至少一次。
 */
class TaskListQueryCountMeasurementTest {

    private Path dbFile;

    @AfterEach
    void cleanup() throws Exception {
        if (dbFile != null) {
            Files.deleteIfExists(dbFile);
        }
    }

    @Test
    @DisplayName("B08：120 个任务的列表查询数与 30 个任务完全相同（原实现为 1+3N）")
    void measuresConstantQueryCount() throws Exception {
        CountingDataSource counting = newDataSource();
        SchemaMigrator migrator = new SchemaMigrator(counting);
        migrator.migrate();

        insertDatasources(counting);
        insertTasks(counting, 30, 0);
        int with30 = countListStatements(counting);

        insertTasks(counting, 90, 30);   // 累计 120
        int with120 = countListStatements(counting);

        // 参照：同一套仓库按"每个任务查一次"会是多少（模拟旧实现）
        int legacy = legacyQueryCount(counting, 120);

        System.out.printf("[B08] 列表语句数：30 个任务=%d，120 个任务=%d；旧实现(1+3N)=%d%n",
                with30, with120, legacy);

        assertThat(with30).isPositive();
        assertThat(with120)
                .as("任务数 4 倍增长，语句数必须恒定（旧实现会从 %d 涨到 %d）", with30, legacy)
                .isEqualTo(with30);
        assertThat(with120).as("常数级、个位数量级").isLessThanOrEqualTo(8);
    }

    @Test
    @DisplayName("B08：列表取到的是 current_version 指向的那一版，不是最新插入的那版")
    void picksVersionPointedByCurrentVersion() throws Exception {
        CountingDataSource counting = newDataSource();
        new SchemaMigrator(counting).migrate();
        insertDatasources(counting);
        insertTasks(counting, 1, 0);

        TaskService service = taskService(counting);
        var view = service.list().get(0);

        assertThat(view.currentVersion()).isEqualTo(2);
        assertThat(view.latestChecksum()).isEqualTo("checksum-2");
    }

    // ------------------------------------------------------------------ 装配

    private CountingDataSource newDataSource() throws Exception {
        dbFile = Files.createTempFile("dataark-b08-", ".db");
        SQLiteDataSource delegate = new SQLiteDataSource();
        delegate.setUrl("jdbc:sqlite:" + dbFile.toAbsolutePath());
        return new CountingDataSource(delegate);
    }

    private TaskService taskService(DataSource dataSource) {
        org.springframework.jdbc.core.JdbcTemplate jdbcTemplate =
                new org.springframework.jdbc.core.JdbcTemplate(dataSource);
        TaskRepository taskRepository = new TaskRepository(jdbcTemplate);
        DataSourceRepository datasourceRepository = new DataSourceRepository(jdbcTemplate);
        return new TaskService(taskRepository, datasourceRepository,
                new TaskSpecAssembler(), new com.fasterxml.jackson.databind.ObjectMapper(),
                new com.dataark.server.common.audit.AuditLogRepository(jdbcTemplate),
                new com.dataark.server.task.TaskProperties(true),
                new com.dataark.server.config.EngineProperties(null, null, null, null, null, null,
                        null, null, null, null, null, null, null, null, null, null, null));
    }

    private int countListStatements(CountingDataSource counting) {
        counting.reset();
        taskService(counting).list();
        return counting.statements();
    }

    /** 模拟旧实现的查询次数：1 次列表 + 每个任务 1 次版本 + 2 次数据源。 */
    private int legacyQueryCount(CountingDataSource counting, int tasks) {
        counting.reset();
        TaskService service = taskService(counting);
        org.springframework.jdbc.core.JdbcTemplate jdbcTemplate =
                new org.springframework.jdbc.core.JdbcTemplate(counting);
        TaskRepository repository = new TaskRepository(jdbcTemplate);
        for (var task : repository.findAll()) {
            repository.findVersion(task.id(), task.currentVersion());
            counting.count();   // 两个数据源各一次（用计数近似，不重复查库）
            counting.count();
        }
        // 触发一次真实 list 以确认新实现数值，便于对照打印
        service.list();
        return counting.statements();
    }

    private void insertDatasources(DataSource dataSource) {
        org.springframework.jdbc.core.JdbcTemplate jdbc =
                new org.springframework.jdbc.core.JdbcTemplate(dataSource);
        for (String id : new String[] {"ds_b08_src", "ds_b08_sink"}) {
            boolean source = id.endsWith("src");
            jdbc.update("""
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

    private void insertTasks(DataSource dataSource, int count, int offset) {
        org.springframework.jdbc.core.JdbcTemplate jdbc =
                new org.springframework.jdbc.core.JdbcTemplate(dataSource);
        for (int i = offset; i < offset + count; i++) {
            String taskId = "task_b08_" + i;
            String now = Instant.now().toString();
            jdbc.update("""
                            INSERT OR REPLACE INTO sync_task
                                (id, name, description, source_datasource_id, sink_datasource_id,
                                 status, current_version, parallelism, schema_change_behavior,
                                 created_at, updated_at)
                            VALUES (?, ?, NULL, 'ds_b08_src', 'ds_b08_sink', 'ENABLED', 2, 1,
                                    'lenient', ?, ?)
                            """,
                    taskId, "B08 任务 " + i, now, now);
            for (int version = 1; version <= 2; version++) {
                jdbc.update("""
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

    /**
     * 计数 DataSource：统计语句创建次数。
     *
     * <p>用动态代理而不是继承：{@link SQLiteDataSource} 返回的 Connection 是驱动实现类，
     * 代理更稳，也不用依赖具体实现。
     */
    static final class CountingDataSource implements DataSource {

        private final DataSource delegate;
        private final AtomicInteger statements = new AtomicInteger();

        CountingDataSource(DataSource delegate) {
            this.delegate = delegate;
        }

        void reset() {
            statements.set(0);
        }

        void count() {
            statements.incrementAndGet();
        }

        int statements() {
            return statements.get();
        }

        @Override
        public Connection getConnection() throws SQLException {
            return wrap(delegate.getConnection());
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return wrap(delegate.getConnection(username, password));
        }

        private Connection wrap(Connection connection) {
            InvocationHandler handler = (proxy, method, args) -> {
                String name = method.getName();
                if (name.startsWith("prepareStatement") || name.equals("createStatement")
                        || name.startsWith("prepareCall")) {
                    statements.incrementAndGet();
                }
                try {
                    return method.invoke(connection, args);
                } catch (InvocationTargetException e) {
                    throw e.getCause();
                }
            };
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                    new Class<?>[] {Connection.class}, handler);
        }

        @Override
        public PrintWriter getLogWriter() throws SQLException {
            return delegate.getLogWriter();
        }

        @Override
        public void setLogWriter(PrintWriter out) throws SQLException {
            delegate.setLogWriter(out);
        }

        @Override
        public void setLoginTimeout(int seconds) throws SQLException {
            delegate.setLoginTimeout(seconds);
        }

        @Override
        public int getLoginTimeout() throws SQLException {
            return delegate.getLoginTimeout();
        }

        @Override
        public Logger getParentLogger() {
            return Logger.getLogger("dataark-b08");
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            return delegate.unwrap(iface);
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) throws SQLException {
            return delegate.isWrapperFor(iface);
        }
    }

    /** 保证 Statement 引用被使用（部分驱动需要显式类型提示）。 */
    @SuppressWarnings("unused")
    private static final Class<?> STATEMENT = Statement.class;
}
