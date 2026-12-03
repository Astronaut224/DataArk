package com.dataark.server.datasource.probe;

import com.dataark.server.datasource.DataSourceType;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 分级连接测试：
 *
 * <pre>
 * MySQL : TCP 连通性 → JDBC 认证 + SELECT 1
 * Doris : TCP 连通性 → JDBC 认证 + SELECT 1 → FE HTTP 端口（Stream Load 入口）
 * </pre>
 *
 * <p>任一步失败即停止后续步骤，并把未执行步骤标记为 SKIPPED，避免 UI 出现“部分成功”的误读。
 * 失败原因统一经 {@link ProbeErrorDescriber} 脱敏。
 */
@Service
public class DefaultConnectionTestService implements ConnectionTestService {

    private static final Logger log = LoggerFactory.getLogger(DefaultConnectionTestService.class);

    private static final String STEP_TCP = "TCP 连通性";
    private static final String STEP_JDBC = "JDBC 认证与查询";
    private static final String STEP_HTTP = "FE HTTP 端口";

    private static final List<String> MYSQL_STEPS = List.of(STEP_TCP, STEP_JDBC);
    private static final List<String> DORIS_STEPS = List.of(STEP_TCP, STEP_JDBC, STEP_HTTP);

    private final TcpProbe tcpProbe;
    private final JdbcProbe jdbcProbe;
    private final HttpProbe httpProbe;
    private final ProbeProperties properties;

    public DefaultConnectionTestService(
            TcpProbe tcpProbe, JdbcProbe jdbcProbe, HttpProbe httpProbe, ProbeProperties properties) {
        this.tcpProbe = tcpProbe;
        this.jdbcProbe = jdbcProbe;
        this.httpProbe = httpProbe;
        this.properties = properties;
    }

    @Override
    public ConnectionTestResult test(ConnectionTarget target) {
        Instant checkedAt = Instant.now();
        List<ProbeStep> steps = new ArrayList<>();

        long started = System.nanoTime();
        try {
            tcpProbe.check(target.host(), target.port(), properties.connectTimeoutMs());
            steps.add(ProbeStep.pass(STEP_TCP, target.host() + ":" + target.port() + " 可建连", elapsedMs(started)));
        } catch (Exception e) {
            log.debug("TCP 探测失败 target={}", target, e);
            steps.add(ProbeStep.fail(STEP_TCP, ProbeErrorDescriber.describe(e), elapsedMs(started)));
            return failure(target.type(), checkedAt, steps, null, STEP_TCP);
        }

        String serverVersion;
        started = System.nanoTime();
        try {
            JdbcProbeResult result = jdbcProbe.check(target, properties.connectTimeoutMs(), properties.readTimeoutMs());
            serverVersion = (result.productName() + " " + result.productVersion()).trim();
            steps.add(ProbeStep.pass(STEP_JDBC, "SELECT 1 通过：" + serverVersion, elapsedMs(started)));
        } catch (Exception e) {
            log.debug("JDBC 探测失败 target={}", target, e);
            steps.add(ProbeStep.fail(STEP_JDBC, ProbeErrorDescriber.describe(e), elapsedMs(started)));
            return failure(target.type(), checkedAt, steps, null, STEP_JDBC);
        }

        if (target.type() == DataSourceType.DORIS) {
            Integer httpPort = target.httpPort();
            if (httpPort == null) {
                steps.add(ProbeStep.fail(STEP_HTTP, "未配置 FE HTTP 端口", 0L));
                return failure(target.type(), checkedAt, steps, serverVersion, STEP_HTTP);
            }
            started = System.nanoTime();
            try {
                int statusCode = httpProbe.check(target.host(), httpPort, "/api/health", properties.httpTimeoutMs());
                long durationMs = elapsedMs(started);
                if (statusCode >= 200 && statusCode < 400) {
                    steps.add(ProbeStep.pass(STEP_HTTP, "HTTP " + httpPort + " 返回 " + statusCode, durationMs));
                } else {
                    steps.add(ProbeStep.fail(STEP_HTTP, "HTTP " + httpPort + " 返回状态码 " + statusCode, durationMs));
                    return failure(target.type(), checkedAt, steps, serverVersion, STEP_HTTP);
                }
            } catch (Exception e) {
                log.debug("Doris FE HTTP 探测失败 target={}", target, e);
                steps.add(ProbeStep.fail(STEP_HTTP, ProbeErrorDescriber.describe(e), elapsedMs(started)));
                return failure(target.type(), checkedAt, steps, serverVersion, STEP_HTTP);
            }
        }

        String summary = serverVersion == null ? "连接测试通过" : "连接测试通过（" + serverVersion + "）";
        return new ConnectionTestResult(true, summary, serverVersion, List.copyOf(steps), checkedAt);
    }

    private static ConnectionTestResult failure(
            DataSourceType type,
            Instant checkedAt,
            List<ProbeStep> steps,
            String serverVersion,
            String failedStep) {
        List<String> plan = type == DataSourceType.DORIS ? DORIS_STEPS : MYSQL_STEPS;
        for (String stepName : plan) {
            boolean recorded = steps.stream().anyMatch(step -> step.name().equals(stepName));
            if (!recorded) {
                steps.add(ProbeStep.skipped(stepName, "前置步骤失败：" + failedStep));
            }
        }
        return new ConnectionTestResult(
                false, "连接测试失败（" + failedStep + "）", serverVersion, List.copyOf(steps), checkedAt);
    }

    private static long elapsedMs(long startedNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
    }
}
