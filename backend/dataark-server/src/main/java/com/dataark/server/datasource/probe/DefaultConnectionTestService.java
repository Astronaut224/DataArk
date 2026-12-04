package com.dataark.server.datasource.probe;

import com.dataark.server.datasource.DataSourceType;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 分级连接测试：
 *
 * <pre>
 * MySQL : TCP 连通性 → JDBC 认证 + SELECT 1 → CDC 权限预检 → binlog 配置预检
 * Doris : TCP 连通性 → JDBC 认证 + SELECT 1 → FE HTTP 端口（Stream Load 入口）
 * </pre>
 *
 * <p><b>分级与短路规则</b>：TCP/JDBC/HTTP 失败属于"连接不可用"，立即停止并把未执行步骤标记 SKIPPED；
 * 而两段 CDC 预检（权限、binlog 配置）失败属于"连得上但按当前配置用不起来"，
 * 记为 {@link ProbeStatus#WARN}，<b>不影响 {@code success}</b>，也不把数据源打成 DOWN。
 * 理由：连接可用与否、与 CDC 前置条件是否满足，是两个维度的问题，
 * 混成一个布尔值只会让页面开始撒谎（现场最常问的恰恰是"到底连没连上"）。
 *
 * <p>失败原因统一经 {@link ProbeErrorDescriber} 脱敏。
 */
@Service
public class DefaultConnectionTestService implements ConnectionTestService {

    private static final Logger log = LoggerFactory.getLogger(DefaultConnectionTestService.class);

    private static final String STEP_TCP = "TCP 连通性";
    private static final String STEP_JDBC = "JDBC 认证与查询";
    private static final String STEP_HTTP = "FE HTTP 端口";
    private static final String STEP_PRIVILEGES = "CDC 权限预检";
    private static final String STEP_BINLOG = "binlog 配置预检";

    private static final List<String> MYSQL_STEPS =
            List.of(STEP_TCP, STEP_JDBC, STEP_PRIVILEGES, STEP_BINLOG);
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
        ServerFacts facts = ServerFacts.empty();
        started = System.nanoTime();
        try {
            JdbcProbeResult result = jdbcProbe.check(target, properties.connectTimeoutMs(), properties.readTimeoutMs());
            serverVersion = (result.productName() + " " + result.productVersion()).trim();
            facts = result.facts();
            steps.add(ProbeStep.pass(STEP_JDBC, "SELECT 1 通过：" + serverVersion, elapsedMs(started)));
        } catch (Exception e) {
            log.debug("JDBC 探测失败 target={}", target, e);
            steps.add(ProbeStep.fail(STEP_JDBC, ProbeErrorDescriber.describe(e), elapsedMs(started)));
            return failure(target.type(), checkedAt, steps, null, STEP_JDBC);
        }

        if (target.type() == DataSourceType.DORIS) {
            return testDoris(target, checkedAt, steps, serverVersion);
        }

        CdcReadiness readiness = MysqlCdcReadiness.evaluate(
                facts, target.database(), target.snapshotLockingNone());

        started = System.nanoTime();
        ProbeStep privilegeStep = privilegeStep(readiness, facts, elapsedMs(started));
        steps.add(privilegeStep);

        started = System.nanoTime();
        ProbeStep binlogStep = binlogStep(readiness, elapsedMs(started));
        steps.add(binlogStep);

        boolean attention = privilegeStep.status() == ProbeStatus.WARN || binlogStep.status() == ProbeStatus.WARN;
        String summary = attention
                ? "连接可用，但 CDC 前置条件有 " + attentionCount(readiness) + " 项需处理"
                        + (serverVersion.isBlank() ? "" : "（" + serverVersion + "）")
                : "连接测试通过" + (serverVersion.isBlank() ? "" : "（" + serverVersion + "）");
        return new ConnectionTestResult(true, summary, serverVersion, List.copyOf(steps), checkedAt, readiness);
    }

    // ------------------------------------------------------------------ Doris

    private ConnectionTestResult testDoris(
            ConnectionTarget target, Instant checkedAt, List<ProbeStep> steps, String serverVersion) {
        Integer httpPort = target.httpPort();
        if (httpPort == null) {
            steps.add(ProbeStep.fail(STEP_HTTP, "未配置 FE HTTP 端口", 0L));
            return failure(target.type(), checkedAt, steps, serverVersion, STEP_HTTP);
        }
        long started = System.nanoTime();
        try {
            int statusCode = httpProbe.check(target.host(), httpPort, "/api/health", properties.httpTimeoutMs());
            long durationMs = elapsedMs(started);
            if (statusCode >= 200 && statusCode < 400) {
                steps.add(ProbeStep.pass(STEP_HTTP, "HTTP " + httpPort + " 返回 " + statusCode, durationMs));
                String summary = serverVersion == null || serverVersion.isBlank()
                        ? "连接测试通过"
                        : "连接测试通过（" + serverVersion + "）";
                return new ConnectionTestResult(true, summary, serverVersion, List.copyOf(steps), checkedAt);
            }
            steps.add(ProbeStep.fail(STEP_HTTP, "HTTP " + httpPort + " 返回状态码 " + statusCode, durationMs));
            return failure(target.type(), checkedAt, steps, serverVersion, STEP_HTTP);
        } catch (Exception e) {
            log.debug("Doris FE HTTP 探测失败 target={}", target, e);
            steps.add(ProbeStep.fail(STEP_HTTP, ProbeErrorDescriber.describe(e), elapsedMs(started)));
            return failure(target.type(), checkedAt, steps, serverVersion, STEP_HTTP);
        }
    }

    // ------------------------------------------------------------------ 预检步骤

    private static ProbeStep privilegeStep(CdcReadiness readiness, ServerFacts facts, long durationMs) {
        if (!facts.hasData()) {
            return ProbeStep.warn(STEP_PRIVILEGES,
                    "未能读取授权信息（SHOW GRANTS 与实测均无结果），无法预检；"
                            + "请由 DBA 手工核对 SELECT / SHOW DATABASES / REPLICATION SLAVE / REPLICATION CLIENT",
                    durationMs);
        }
        List<PrivilegeCheck> problems = readiness.privileges().stream()
                .filter(PrivilegeCheck::isProblem)
                .toList();
        List<PrivilegeCheck> unknown = readiness.privileges().stream()
                .filter(check -> check.required() && check.state() == PrivilegeCheck.GrantState.UNKNOWN)
                .toList();
        if (problems.isEmpty() && unknown.isEmpty()) {
            String detail = "REPLICATION CLIENT / REPLICATION SLAVE / SELECT / SHOW DATABASES 均已具备";
            boolean reloadExempt = readiness.privileges().stream()
                    .anyMatch(check -> MysqlCdcReadiness.PRIV_RELOAD.equals(check.privilege()) && !check.required());
            if (reloadExempt) {
                detail += "；RELOAD 因「快照不加锁」不再要求";
            }
            return ProbeStep.pass(STEP_PRIVILEGES, detail, durationMs);
        }
        List<String> parts = new ArrayList<>();
        if (!problems.isEmpty()) {
            parts.add("缺少 " + problems.stream()
                    .map(PrivilegeCheck::privilege)
                    .collect(Collectors.joining("、"))
                    + "（下方附可执行的 GRANT 语句）");
        }
        if (!unknown.isEmpty()) {
            parts.add("无法判定 " + unknown.stream()
                    .map(PrivilegeCheck::privilege)
                    .collect(Collectors.joining("、")));
        }
        return ProbeStep.warn(STEP_PRIVILEGES, String.join("；", parts), durationMs);
    }

    private static ProbeStep binlogStep(CdcReadiness readiness, long durationMs) {
        List<BinlogCheck> blockers = readiness.binlogChecks().stream()
                .filter(BinlogCheck::isBlocker)
                .toList();
        List<BinlogCheck> unknown = readiness.binlogChecks().stream()
                .filter(check -> check.severity() == BinlogCheck.Severity.UNKNOWN)
                .toList();
        long warnings = readiness.warningCount();

        if (blockers.isEmpty() && unknown.isEmpty()) {
            String detail = "log_bin / binlog_format / binlog_row_image 均满足";
            if (warnings > 0) {
                detail += "；另有 " + warnings + " 项建议（见明细）";
            }
            return ProbeStep.pass(STEP_BINLOG, detail, durationMs);
        }
        List<String> parts = new ArrayList<>();
        if (!blockers.isEmpty()) {
            parts.add("不满足 " + blockers.stream()
                    .map(check -> check.variable() + "=" + check.actual() + "（要求 " + check.expected() + "）")
                    .collect(Collectors.joining("、")));
            long restartNeeded = blockers.stream().filter(BinlogCheck::needsRestart).count();
            if (restartNeeded > 0) {
                parts.add(restartNeeded + " 项需 DBA 改配置文件并重启 mysqld");
            }
        }
        if (!unknown.isEmpty()) {
            parts.add("未能读取 " + unknown.stream().map(BinlogCheck::variable).collect(Collectors.joining("、")));
        }
        return ProbeStep.warn(STEP_BINLOG, String.join("；", parts), durationMs);
    }

    private static long attentionCount(CdcReadiness readiness) {
        long unknownPrivileges = readiness.privileges().stream()
                .filter(check -> check.required() && check.state() == PrivilegeCheck.GrantState.UNKNOWN)
                .count();
        long unknownBinlog = readiness.binlogChecks().stream()
                .filter(check -> check.severity() == BinlogCheck.Severity.UNKNOWN)
                .count();
        return readiness.blockers().size() + unknownPrivileges + unknownBinlog;
    }

    // ------------------------------------------------------------------ 失败收尾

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
