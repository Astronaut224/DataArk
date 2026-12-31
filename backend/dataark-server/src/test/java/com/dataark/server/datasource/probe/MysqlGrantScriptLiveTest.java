package com.dataark.server.datasource.probe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dataark.server.datasource.DataSourceType;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * 真实 MySQL 多库授权验证（#31 / T03）。
 *
 * <p>只在显式提供一次性实例环境变量时运行（由 {@code tests/datasource-grant/run.sh} 启动
 * MySQL 8.0.46 容器并注入）。验证链路是：受限账号 → 平台预检生成完整脚本 →
 * root 只执行一次该脚本 → 同一受限账号验证库可见性、跨库 SELECT 与复制权限。
 *
 * <p>本测试会创建并删除合成库/合成账号，只能对一次性实例运行，禁止指向任何业务库。
 */
@EnabledIfEnvironmentVariable(named = "DATAARK_GRANT_TEST_HOST", matches = ".+")
class MysqlGrantScriptLiveTest {

    private static final String DB_A = "grant_demo_a";
    private static final String DB_B = "grant_demo_b";

    @Test
    @DisplayName("真实 MySQL 8.0.46：受限账号经平台完整脚本一次性授权后可跨库读取并具备 CDC 权限")
    void completeGrantScriptOpensAllDatabasesOnce() throws Exception {
        String host = env("DATAARK_GRANT_TEST_HOST");
        int port = Integer.parseInt(env("DATAARK_GRANT_TEST_PORT"));
        String rootUser = env("DATAARK_GRANT_TEST_ROOT_USER");
        String rootPassword = env("DATAARK_GRANT_TEST_ROOT_PASSWORD");
        String appUser = env("DATAARK_GRANT_TEST_APP_USER");
        String appPassword = env("DATAARK_GRANT_TEST_APP_PASSWORD");
        assertThat(appUser).matches("[A-Za-z0-9_]{1,32}");

        Properties rootProps = credentials(rootUser, rootPassword);
        try (Connection root = DriverManager.getConnection(
                "jdbc:mysql://" + host + ":" + port + "/?useSSL=false"
                        + "&allowPublicKeyRetrieval=true&serverTimezone=UTC&characterEncoding=UTF-8",
                rootProps)) {
            try {
                prepare(root, appUser, appPassword);
                System.out.println("[INFO] MySQL version=" + scalar(root, "SELECT VERSION()"));

                ConnectionTarget target = new ConnectionTarget(
                        DataSourceType.MYSQL, host, port, null, DB_A, appUser, appPassword, false);
                DriverManagerJdbcProbe probe = new DriverManagerJdbcProbe(
                        new ProbeProperties(5000, 5000, 3000, true));
                JdbcProbeResult before = probe.check(target, 5000, 5000);
                assertThat(before.productName()).containsIgnoringCase("MySQL");
                assertThat(before.facts().currentUser()).isEqualTo(appUser + "@%");

                try (Connection app = appConnection(host, port, appUser, appPassword)) {
                    assertThat(databaseNames(app)).contains(DB_A).doesNotContain(DB_B);
                    System.out.println("[PASS] 授权前：受限账号的 SHOW DATABASES 看不到 " + DB_B);
                    assertThatThrownBy(() -> scalar(app, "SELECT v FROM " + DB_B + ".t_b LIMIT 1"))
                            .isInstanceOf(SQLException.class)
                            .hasMessageContaining("denied");
                    System.out.println("[PASS] 授权前：受限账号读取 " + DB_B + ".t_b 被拒绝");
                }

                CdcReadiness readiness = MysqlCdcReadiness.evaluate(before.facts(), DB_A, false);
                CdcReadiness noLock = MysqlCdcReadiness.evaluate(before.facts(), DB_A, true);
                assertThat(readiness.grantScript()).isNotBlank()
                        .contains("SELECT, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT")
                        .contains("GRANT RELOAD ON *.*")
                        .contains("`" + appUser + "`@`%`")
                        .doesNotContain("ON `" + DB_A + "`.*");
                assertThat(noLock.grantScript()).isNotBlank()
                        .contains("SELECT, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT")
                        .doesNotContain("RELOAD")
                        .doesNotContain("FLUSH_TABLES");
                System.out.println("[PASS] 平台预检生成完整全局脚本（加锁）与不含 RELOAD/FLUSH_TABLES 的不加锁脚本");
                System.out.println("[INFO] grantScript SHA-256=" + sha256(readiness.grantScript()));
                System.out.println("----- generated grantScript (synthetic account) -----");
                System.out.println(readiness.grantScript());
                System.out.println("----- end generated grantScript -----");

                List<String> executable = executableStatements(readiness.grantScript());
                assertThat(executable).hasSize(2);
                assertThat(executable).allMatch(statement -> statement.startsWith("GRANT "));
                // 关键：只执行平台生成的脚本一次，不手工追加任何库级/表级 GRANT
                for (String statement : executable) {
                    execute(root, statement);
                }
                System.out.println("[PASS] root 仅执行平台生成脚本中的 " + executable.size() + " 条语句一次");

                JdbcProbeResult after = probe.check(target, 5000, 5000);
                CdcReadiness afterReadiness = MysqlCdcReadiness.evaluate(after.facts(), DB_A, false);
                assertThat(afterReadiness.grantScript()).isEmpty();
                assertThat(afterReadiness.blockers()).isEmpty();
                System.out.println("[PASS] 授权后重新预检：全局基线已满足，不再生成 GRANT 脚本");

                try (Connection app = appConnection(host, port, appUser, appPassword)) {
                    assertThat(databaseNames(app)).contains(DB_A, DB_B);
                    System.out.println("[PASS] 授权后：同一受限账号的 SHOW DATABASES 能看到 " + DB_A + " 与 " + DB_B);
                    assertThat(scalar(app, "SELECT v FROM " + DB_B + ".t_b LIMIT 1")).isEqualTo("b-row");
                    System.out.println("[PASS] 授权后：同一受限账号可读取原先无权限的 " + DB_B + ".t_b");

                    executeQuery(app, "SHOW MASTER STATUS");
                    System.out.println("[PASS] 授权后：SHOW MASTER STATUS 可用");
                    executeQuery(app, "SHOW BINLOG EVENTS LIMIT 1");
                    System.out.println("[PASS] 授权后：SHOW BINLOG EVENTS 可用");

                    List<String> grants = strings(app, "SHOW GRANTS");
                    assertThat(grants).anyMatch(line -> line.contains("GRANT SELECT")
                            && line.contains("SHOW DATABASES")
                            && line.contains("REPLICATION SLAVE")
                            && line.contains("REPLICATION CLIENT"));
                    assertThat(grants).anyMatch(line -> line.contains("RELOAD"));
                    System.out.println("[PASS] 授权后：SHOW GRANTS 包含 SELECT / SHOW DATABASES / 复制权限 / RELOAD");

                    // 仅在本测试的一次性容器里验证锁能力；生产源库预检不会执行该语句
                    try (Statement statement = app.createStatement()) {
                        statement.execute("FLUSH TABLES WITH READ LOCK");
                        try {
                            System.out.println("[PASS] 授权后：一次性实例上 FLUSH TABLES WITH READ LOCK 可用（仅测试环境）");
                        } finally {
                            statement.execute("UNLOCK TABLES");
                        }
                    }
                }
            } finally {
                cleanup(root, appUser);
            }
        }
    }

    private static void prepare(Connection root, String appUser, String appPassword) throws SQLException {
        cleanup(root, appUser);
        execute(root, "CREATE DATABASE " + DB_A);
        execute(root, "CREATE DATABASE " + DB_B);
        execute(root, "CREATE TABLE " + DB_A + ".t_a (id INT PRIMARY KEY, v VARCHAR(32))");
        execute(root, "CREATE TABLE " + DB_B + ".t_b (id INT PRIMARY KEY, v VARCHAR(32))");
        execute(root, "INSERT INTO " + DB_A + ".t_a VALUES (1, 'a-row')");
        execute(root, "INSERT INTO " + DB_B + ".t_b VALUES (1, 'b-row')");
        execute(root, "CREATE USER " + literal(appUser) + "@'%' IDENTIFIED BY " + literal(appPassword));
        execute(root, "GRANT SELECT ON " + DB_A + ".t_a TO " + literal(appUser) + "@'%'");
    }

    private static void cleanup(Connection root, String appUser) {
        try {
            execute(root, "DROP DATABASE IF EXISTS " + DB_A);
            execute(root, "DROP DATABASE IF EXISTS " + DB_B);
            execute(root, "DROP USER IF EXISTS " + literal(appUser) + "@'%'");
        } catch (SQLException e) {
            System.out.println("[WARN] cleanup failed: " + e.getMessage());
        }
    }

    private static Connection appConnection(String host, int port, String user, String password)
            throws SQLException {
        return DriverManager.getConnection(
                "jdbc:mysql://" + host + ":" + port + "/" + DB_A + "?useSSL=false"
                        + "&allowPublicKeyRetrieval=true&serverTimezone=UTC&characterEncoding=UTF-8",
                credentials(user, password));
    }

    private static Properties credentials(String user, String password) {
        Properties properties = new Properties();
        properties.setProperty("user", user);
        properties.setProperty("password", password);
        return properties;
    }

    private static List<String> executableStatements(String script) {
        List<String> statements = new ArrayList<>();
        for (String raw : script.split("\\R")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("--")) {
                continue;
            }
            assertThat(line).as("脚本可执行行必须以分号结束").endsWith(";");
            statements.add(line);
        }
        return statements;
    }

    private static List<String> databaseNames(Connection connection) throws SQLException {
        return strings(connection, "SHOW DATABASES");
    }

    private static List<String> strings(Connection connection, String sql) throws SQLException {
        List<String> values = new ArrayList<>();
        try (Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery(sql)) {
            while (resultSet.next()) {
                values.add(resultSet.getString(1));
            }
        }
        return values;
    }

    private static String scalar(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery(sql)) {
            return resultSet.next() ? resultSet.getString(1) : null;
        }
    }

    private static void executeQuery(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery(sql)) {
            while (resultSet.next()) {
                // 只验证语句可执行；不依赖具体 binlog 内容
            }
        }
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static String literal(String value) {
        return "'" + value.replace("\\", "\\\\").replace("'", "''") + "'";
    }

    private static String env(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("缺少环境变量 " + name);
        }
        return value;
    }

    private static String sha256(String text) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().withUpperCase().formatHex(digest);
    }
}
