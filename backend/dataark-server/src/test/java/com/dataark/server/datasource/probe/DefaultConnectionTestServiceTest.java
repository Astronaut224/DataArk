package com.dataark.server.datasource.probe;

import static org.assertj.core.api.Assertions.assertThat;

import com.dataark.server.datasource.DataSourceType;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class DefaultConnectionTestServiceTest {

    private static final ProbeProperties PROPERTIES = new ProbeProperties(100, 200, 300, true);

    private static ConnectionTarget mysqlTarget() {
        return new ConnectionTarget(DataSourceType.MYSQL, "127.0.0.1", 3306, null, "demo", "reader", "p@ss");
    }

    private static ConnectionTarget dorisTarget() {
        return new ConnectionTarget(DataSourceType.DORIS, "127.0.0.1", 9030, 8030, "demo", "writer", "p@ss");
    }

    /** 权限齐全、binlog 配置合格的源库事实。 */
    private static ServerFacts goodFacts() {
        return new ServerFacts(
                "reader@%",
                List.of("GRANT SELECT, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT, RELOAD"
                        + " ON *.* TO `reader`@`%`"),
                Map.of(
                        "log_bin", "ON",
                        "binlog_format", "ROW",
                        "binlog_row_image", "FULL",
                        "binlog_row_value_options", "",
                        "binlog_expire_logs_seconds", "2592000"),
                Map.of(
                        ServerFacts.MASTER_STATUS, CapabilityProbe.OK,
                        ServerFacts.BINLOG_EVENTS, CapabilityProbe.OK),
                Map.of());
    }

    private static DefaultConnectionTestService service(
            TcpProbe tcp, JdbcProbe jdbc, HttpProbe http) {
        return new DefaultConnectionTestService(tcp, jdbc, http, PROPERTIES);
    }

    private static DefaultConnectionTestService serviceWithFacts(ServerFacts facts) {
        return service(
                (host, port, timeout) -> {},
                (target, connectTimeout, readTimeout) -> new JdbcProbeResult("MySQL", "8.0.36", facts),
                (host, port, path, timeout) -> 200);
    }

    @Test
    @DisplayName("MySQL：权限与 binlog 都合格时四步全通过，并带出可判定的 CDC 就绪报告")
    void mysqlSuccess() {
        ConnectionTestResult result = serviceWithFacts(goodFacts()).test(mysqlTarget());

        assertThat(result.success()).isTrue();
        assertThat(result.serverVersion()).isEqualTo("MySQL 8.0.36");
        assertThat(result.summary()).contains("连接测试通过").contains("8.0.36");
        assertThat(result.steps()).hasSize(4).allMatch(step -> step.status() == ProbeStatus.PASS);
        assertThat(result.steps().get(0).name()).isEqualTo("TCP 连通性");
        assertThat(result.steps().get(2).name()).isEqualTo("CDC 权限预检");
        assertThat(result.steps().get(3).name()).isEqualTo("binlog 配置预检");
        assertThat(result.cdcReadiness()).isNotNull();
        assertThat(result.cdcReadiness().blockers()).isEmpty();
        assertThat(result.cdcReadiness().grantScript()).isEmpty();
        assertThat(result.checkedAt()).isNotNull();
    }

    @Test
    @DisplayName("MySQL：缺 REPLICATION 权限时连接仍算成功，但预检 WARN 并给出 GRANT 语句")
    void mysqlMissingReplicationPrivilegesWarns() {
        ServerFacts facts = new ServerFacts(
                "reader@%",
                List.of("GRANT SELECT, SHOW DATABASES ON *.* TO `reader`@`%`"),
                goodFacts().variables(),
                Map.of(
                        ServerFacts.MASTER_STATUS, CapabilityProbe.DENIED,
                        ServerFacts.BINLOG_EVENTS, CapabilityProbe.DENIED),
                Map.of(ServerFacts.MASTER_STATUS, "服务端拒绝（需要相应复制权限）"));

        ConnectionTestResult result = serviceWithFacts(facts).test(mysqlTarget());

        // 关键语义：连得上就是连得上，缺权限不把数据源判成 DOWN
        assertThat(result.success()).isTrue();
        assertThat(result.summary()).contains("连接可用").contains("需处理");
        assertThat(result.steps().get(2).status()).isEqualTo(ProbeStatus.WARN);
        assertThat(result.steps().get(2).detail()).contains("REPLICATION CLIENT").contains("REPLICATION SLAVE");
        assertThat(result.steps().get(3).status()).isEqualTo(ProbeStatus.PASS);
        assertThat(result.cdcReadiness().blockers()).anyMatch(text -> text.contains("REPLICATION CLIENT"));
        assertThat(result.cdcReadiness().grantStatements()).anyMatch(text ->
                text.startsWith("GRANT ") && text.contains("REPLICATION CLIENT") && text.contains("ON *.*"));
        assertThat(result.cdcReadiness().grantScript())
                .contains("SELECT, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT")
                .contains("GRANT RELOAD ON *.*");
    }

    @Test
    @DisplayName("MySQL：binlog 未开启时预检 WARN，并明确写出需要 DBA 改配置重启")
    void mysqlBinlogBlockersWarn() {
        ServerFacts facts = new ServerFacts(
                "reader@%",
                goodFacts().grants(),
                Map.of("log_bin", "OFF", "binlog_format", "STATEMENT", "binlog_row_image", "MINIMAL"),
                goodFacts().capabilities(),
                Map.of());

        ConnectionTestResult result = serviceWithFacts(facts).test(mysqlTarget());

        assertThat(result.success()).isTrue();
        assertThat(result.steps().get(3).status()).isEqualTo(ProbeStatus.WARN);
        assertThat(result.steps().get(3).detail()).contains("log_bin=OFF").contains("重启 mysqld");
        assertThat(result.cdcReadiness().binlogChecks())
                .anyMatch(check -> "log_bin".equals(check.variable()) && check.needsRestart());
    }

    @Test
    @DisplayName("MySQL：读不到授权与变量时预检只能报「无法判定」，不能默认通过")
    void mysqlWithoutFactsIsHonest() {
        ConnectionTestResult result = service(
                (host, port, timeout) -> {},
                (target, connectTimeout, readTimeout) -> new JdbcProbeResult("MySQL", "8.0.36"),
                (host, port, path, timeout) -> 200).test(mysqlTarget());

        assertThat(result.success()).isTrue();
        assertThat(result.steps()).hasSize(4);
        assertThat(result.steps().get(2).status()).isEqualTo(ProbeStatus.WARN);
        assertThat(result.steps().get(2).detail()).contains("无法预检");
        assertThat(result.steps().get(3).status()).isEqualTo(ProbeStatus.WARN);
        assertThat(result.steps().get(3).detail()).contains("未能读取");
    }

    @Test
    @DisplayName("MySQL：开启「快照不加锁」后 RELOAD 不再算缺项")
    void mysqlSnapshotLockingNoneExemptsReload() {
        ServerFacts facts = new ServerFacts(
                "reader@%",
                List.of("GRANT SELECT, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT, RELOAD"
                        + " ON *.* TO `reader`@`%`"),
                goodFacts().variables(),
                goodFacts().capabilities(),
                Map.of());
        ConnectionTarget target = new ConnectionTarget(
                DataSourceType.MYSQL, "127.0.0.1", 3306, null, "demo", "reader", "p@ss", true);

        ConnectionTestResult result = serviceWithFacts(facts).test(target);

        assertThat(result.steps().get(2).status()).isEqualTo(ProbeStatus.PASS);
        assertThat(result.steps().get(2).detail()).contains("RELOAD").contains("不再要求");
        assertThat(result.cdcReadiness().notes()).anyMatch(text -> text.contains("快照不加锁"));
    }

    @Test
    @DisplayName("TCP 不通时立即失败，后续步骤（含两段预检）标记 SKIPPED")
    void tcpFailureSkipsJdbc() {
        DefaultConnectionTestService service = service(
                (host, port, timeout) -> {
                    throw new ConnectException("refused");
                },
                (target, connectTimeout, readTimeout) -> {
                    throw new AssertionError("JDBC 不应被调用");
                },
                (host, port, path, timeout) -> 200);

        ConnectionTestResult result = service.test(mysqlTarget());

        assertThat(result.success()).isFalse();
        assertThat(result.steps()).hasSize(4);
        assertThat(result.steps().get(0).status()).isEqualTo(ProbeStatus.FAIL);
        assertThat(result.steps().get(0).detail()).contains("端口不可达");
        assertThat(result.steps().subList(1, 4)).allMatch(step -> step.status() == ProbeStatus.SKIPPED);
        assertThat(result.summary()).contains("TCP 连通性");
    }

    @Test
    @DisplayName("认证失败给出的原因可读且不含原始异常文本")
    void jdbcAuthFailureIsDescribed() {
        DefaultConnectionTestService service = service(
                (host, port, timeout) -> {},
                (target, connectTimeout, readTimeout) -> {
                    throw new SQLException("Access denied for user 'reader'@'10.0.0.9'", "28000", 1045);
                },
                (host, port, path, timeout) -> 200);

        ConnectionTestResult result = service.test(mysqlTarget());

        assertThat(result.success()).isFalse();
        assertThat(result.steps().get(1).status()).isEqualTo(ProbeStatus.FAIL);
        assertThat(result.steps().get(1).detail()).contains("认证失败").contains("1045");
        assertThat(result.steps().get(1).detail()).doesNotContain("reader").doesNotContain("10.0.0.9");
    }

    @Test
    @DisplayName("超时映射为「连接超时」")
    void timeoutIsDescribed() {
        DefaultConnectionTestService service = service(
                (host, port, timeout) -> {
                    throw new SocketTimeoutException("timed out");
                },
                (target, connectTimeout, readTimeout) -> new JdbcProbeResult("MySQL", "8.0.36"),
                (host, port, path, timeout) -> 200);

        ConnectionTestResult result = service.test(mysqlTarget());

        assertThat(result.steps().get(0).status()).isEqualTo(ProbeStatus.FAIL);
        assertThat(result.steps().get(0).detail()).isEqualTo("连接超时");
    }

    @Test
    @DisplayName("Doris：TCP、JDBC、FE HTTP 三步全部通过，且不跑 MySQL 专属预检")
    void dorisSuccess() {
        DefaultConnectionTestService service = service(
                (host, port, timeout) -> {},
                (target, connectTimeout, readTimeout) -> new JdbcProbeResult("MySQL", "5.7.99"),
                (host, port, path, timeout) -> 200);

        ConnectionTestResult result = service.test(dorisTarget());

        assertThat(result.success()).isTrue();
        assertThat(result.steps()).hasSize(3).allMatch(step -> step.status() == ProbeStatus.PASS);
        assertThat(result.steps().get(2).name()).isEqualTo("FE HTTP 端口");
        assertThat(result.steps().get(2).detail()).contains("8030").contains("200");
        assertThat(result.cdcReadiness()).isNull();
    }

    @Test
    @DisplayName("Doris：FE HTTP 不可达时失败，但保留已获得的数据库版本")
    void dorisHttpFailureKeepsVersion() {
        DefaultConnectionTestService service = service(
                (host, port, timeout) -> {},
                (target, connectTimeout, readTimeout) -> new JdbcProbeResult("MySQL", "5.7.99"),
                (host, port, path, timeout) -> {
                    throw new ConnectException("refused");
                });

        ConnectionTestResult result = service.test(dorisTarget());

        assertThat(result.success()).isFalse();
        assertThat(result.serverVersion()).isEqualTo("MySQL 5.7.99");
        assertThat(result.steps()).hasSize(3);
        assertThat(result.steps().get(2).status()).isEqualTo(ProbeStatus.FAIL);
        assertThat(result.summary()).contains("FE HTTP 端口");
    }

    @Test
    @DisplayName("Doris：缺少 FE HTTP 端口时明确报错")
    void dorisWithoutHttpPortFails() {
        DefaultConnectionTestService service = service(
                (host, port, timeout) -> {},
                (target, connectTimeout, readTimeout) -> new JdbcProbeResult("MySQL", "5.7.99"),
                (host, port, path, timeout) -> 200);
        ConnectionTarget target =
                new ConnectionTarget(DataSourceType.DORIS, "127.0.0.1", 9030, null, "demo", "writer", "p@ss");

        ConnectionTestResult result = service.test(target);

        assertThat(result.success()).isFalse();
        assertThat(result.steps().get(2).detail()).contains("未配置 FE HTTP 端口");
    }
}
