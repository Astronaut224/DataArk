package com.dataark.server.datasource.probe;

import static org.assertj.core.api.Assertions.assertThat;

import com.dataark.server.datasource.DataSourceType;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.sql.SQLException;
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

    private static DefaultConnectionTestService service(
            TcpProbe tcp, JdbcProbe jdbc, HttpProbe http) {
        return new DefaultConnectionTestService(tcp, jdbc, http, PROPERTIES);
    }

    @Test
    @DisplayName("MySQL：TCP 与 JDBC 两步均通过时整体成功并带出版本")
    void mysqlSuccess() {
        DefaultConnectionTestService service = service(
                (host, port, timeout) -> {},
                (target, connectTimeout, readTimeout) -> new JdbcProbeResult("MySQL", "8.0.36"),
                (host, port, path, timeout) -> 200);

        ConnectionTestResult result = service.test(mysqlTarget());

        assertThat(result.success()).isTrue();
        assertThat(result.serverVersion()).isEqualTo("MySQL 8.0.36");
        assertThat(result.summary()).contains("连接测试通过").contains("8.0.36");
        assertThat(result.steps()).hasSize(2).allMatch(step -> step.status() == ProbeStatus.PASS);
        assertThat(result.steps().get(0).name()).isEqualTo("TCP 连通性");
        assertThat(result.checkedAt()).isNotNull();
    }

    @Test
    @DisplayName("TCP 不通时立即失败，后续 JDBC 步骤标记 SKIPPED")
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
        assertThat(result.steps()).hasSize(2);
        assertThat(result.steps().get(0).status()).isEqualTo(ProbeStatus.FAIL);
        assertThat(result.steps().get(0).detail()).contains("端口不可达");
        assertThat(result.steps().get(1).status()).isEqualTo(ProbeStatus.SKIPPED);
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
    @DisplayName("Doris：TCP、JDBC、FE HTTP 三步全部通过")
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
