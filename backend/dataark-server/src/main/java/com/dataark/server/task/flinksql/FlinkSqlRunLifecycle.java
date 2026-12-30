package com.dataark.server.task.flinksql;

import com.dataark.engine.flink.EngineException;
import com.dataark.engine.flink.JobStatus;
import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.api.ErrorCodes;
import com.dataark.server.common.audit.ActorContext;
import com.dataark.server.common.audit.AuditLogRepository;
import com.dataark.server.engine.cluster.ClusterEndpoint;
import com.dataark.server.engine.cluster.ClusterInstance;
import com.dataark.server.engine.cluster.DedicatedClusterService;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Flink SQL 运行状态转移的唯一 owner。
 *
 * <p>查询接口只读；后台巡检调用 {@link #reconcileActiveRuns()} 推进状态。停止超时从运行记录自己的
 * 停止请求时间计算，终态释放失败由后续巡检重试，不再依赖页面访问或其他任务类型的审计。
 */
@Service
public class FlinkSqlRunLifecycle {

    private static final Logger log = LoggerFactory.getLogger(FlinkSqlRunLifecycle.class);
    private static final Duration STOPPING_TIMEOUT = Duration.ofMinutes(10);

    private final FlinkSqlRunRepository runRepository;
    private final FlinkSqlJobRunner runner;
    private final DedicatedClusterService dedicatedClusters;
    private final AuditLogRepository auditLogRepository;
    private final FlinkSqlTargetClaimService targetClaims;

    public FlinkSqlRunLifecycle(FlinkSqlRunRepository runRepository,
                                FlinkSqlJobRunner runner,
                                DedicatedClusterService dedicatedClusters,
                                AuditLogRepository auditLogRepository,
                                FlinkSqlTargetClaimService targetClaims) {
        this.runRepository = runRepository;
        this.runner = runner;
        this.dedicatedClusters = dedicatedClusters;
        this.auditLogRepository = auditLogRepository;
        this.targetClaims = targetClaims;
    }

    /** 启动受理：创建 SUBMITTING 运行记录并写受理审计；提交编排仍由运行入口负责。 */
    public FlinkSqlRunRecord beginSubmission(String taskId, int taskVersion) {
        Instant now = Instant.now();
        String runId = "fsqlrun_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String jobName = "dataark-flink-sql-" + taskId + "-v" + taskVersion + "-" + runId;
        FlinkSqlRunRecord run = new FlinkSqlRunRecord(runId, taskId, taskVersion, null, jobName,
                FlinkSqlRunStatus.SUBMITTING, "SUBMIT", 1, "已受理，正在申请专属集群", null,
                null, null, null, null, ActorContext.current(), now, null, null, null, now);
        runRepository.insert(run);
        auditLogRepository.record("FLINK_SQL_RUN_START", "flink_sql_run", runId,
                "task=" + taskId + ",version=" + taskVersion + ",jobName=" + jobName
                        + ",phase=accepted");
        return run;
    }

    public FlinkSqlRunRecord bindCluster(FlinkSqlRunRecord run, ClusterInstance cluster,
                                         ClusterEndpoint endpoint) {
        FlinkSqlRunRecord bound = run.withCluster(cluster.id(), endpoint);
        runRepository.update(bound);
        return bound;
    }

    public FlinkSqlRunRecord markRunning(FlinkSqlRunRecord run, String jobId) {
        Instant now = Instant.now();
        FlinkSqlRunRecord running = run.copy(jobId, FlinkSqlRunStatus.RUNNING,
                "已提交到专属集群，等待作业运行", null, now, null, now);
        runRepository.update(running);
        auditLogRepository.record("FLINK_SQL_RUN_START", "flink_sql_run", run.id(),
                "task=" + run.taskId() + ",version=" + run.taskVersion()
                        + ",jobId=" + jobId + ",jobName=" + run.jobName());
        return running;
    }

    public FlinkSqlRunRecord failSubmission(FlinkSqlRunRecord run, String statusMessage,
                                            String phase, String releaseReason) {
        Instant now = Instant.now();
        FlinkSqlRunRecord failed = run.copy(null, FlinkSqlRunStatus.FAILED, statusMessage, null,
                null, now, now);
        runRepository.update(failed);
        releaseQuietly(run.id(), releaseReason);
        releaseTargetClaimsQuietly(run.taskId());
        auditLogRepository.recordFailure("FLINK_SQL_RUN_START", "flink_sql_run", run.id(),
                "task=" + run.taskId() + ",version=" + run.taskVersion() + ",phase=" + phase
                        + ",reason=" + statusMessage);
        return failed;
    }

    /** 推进所有活跃运行；单条失败只记录日志，不影响同轮其他运行。 */
    public int reconcileActiveRuns() {
        int changed = 0;
        List<FlinkSqlRunRecord> active;
        try {
            active = runRepository.findActiveAll();
        } catch (RuntimeException e) {
            log.warn("读取 Flink SQL 活跃运行失败，将在下一轮重试：{}", safeMessage(e));
            return 0;
        }
        for (FlinkSqlRunRecord run : active) {
            try {
                if (advance(run)) {
                    changed++;
                }
            } catch (RuntimeException e) {
                log.warn("Flink SQL 状态巡检失败 run={}: {}", run.id(), safeMessage(e));
            }
        }
        retryTerminalReleases();
        return changed;
    }

    /** 停止请求：只取消并持久化 STOPPING 与停止时间，不在这里刷新到终态。 */
    public FlinkSqlRunRecord requestStop(String runId) {
        FlinkSqlRunRecord run = requireRun(runId);
        if (run.status().terminal()) {
            return run;
        }
        if (run.status() == FlinkSqlRunStatus.STOPPING) {
            return run;
        }
        if (isBlank(run.jobId())) {
            throw stopRejected(runId, run.jobId(), new ApiException(HttpStatus.CONFLICT,
                    ErrorCodes.CONFLICT, "运行尚未提交成功（没有 jobId），不能停止；当前状态："
                    + run.status()));
        }
        ClusterEndpoint endpoint = run.endpoint();
        if (endpoint == null) {
            throw stopRejected(runId, run.jobId(), new ApiException(HttpStatus.CONFLICT,
                    ErrorCodes.CONFLICT, "运行缺少专属集群端点，不能停止"));
        }
        try {
            runner.cancel(run.jobId(), endpoint);
        } catch (RuntimeException e) {
            if (isJobGone(e)) {
                Instant now = Instant.now();
                FlinkSqlRunRecord canceled = run.copy(null, FlinkSqlRunStatus.CANCELED,
                        "作业在 Flink 中已不存在，已收敛为已取消", null,
                        null, now, now);
                runRepository.update(canceled);
                releaseQuietly(runId, "取消时作业已不存在，回收专属集群");
                releaseTargetClaimsQuietly(run.taskId());
                auditLogRepository.record("FLINK_SQL_RUN_STOP", "flink_sql_run", runId,
                        "jobId=" + run.jobId() + ",jobGone=true");
                return canceled;
            }
            auditLogRepository.recordFailure("FLINK_SQL_RUN_STOP", "flink_sql_run", runId,
                    "jobId=" + run.jobId() + ",mode=cancel,error=" + safeMessage(e));
            throw e;
        }
        Instant now = Instant.now();
        FlinkSqlRunRecord stopping = run.copy(null, FlinkSqlRunStatus.STOPPING,
                "已请求取消（不生成保存点），等待专属集群收敛", null, null, null, now)
                .withStopRequestedAt(now, now);
        runRepository.update(stopping);
        auditLogRepository.record("FLINK_SQL_RUN_STOP", "flink_sql_run", runId,
                "jobId=" + run.jobId() + ",mode=cancel");
        return stopping;
    }

    /** 启动/提交失败路径使用；终态巡检重试也复用。 */
    public void releaseQuietly(String runId, String reason) {
        try {
            dedicatedClusters.releaseByRun(runId, reason);
        } catch (RuntimeException e) {
            log.warn("回收 Flink SQL 专属集群失败 run={}: {}", runId, safeMessage(e));
        }
    }

    /** 运行进入终态后重算任务声明；失败由后台巡检的全量重算继续重试。 */
    private void releaseTargetClaimsQuietly(String taskId) {
        try {
            targetClaims.reconcileTaskClaims(taskId);
        } catch (RuntimeException e) {
            log.warn("重算 Flink SQL 目标声明失败 task={}: {}", taskId, safeMessage(e));
        }
    }

    private boolean advance(FlinkSqlRunRecord original) {
        if (original.status().terminal() || isBlank(original.jobId())) {
            return false;
        }
        ClusterEndpoint endpoint = original.endpoint();
        if (endpoint == null) {
            return false;
        }
        FlinkSqlRunRecord run = original;
        Instant now = Instant.now();
        boolean changed = false;

        if (run.status() == FlinkSqlRunStatus.STOPPING) {
            if (run.stopRequestedAt() == null) {
                // 兼容升级前遗留的 STOPPING 记录：从第一次被巡检观察到的时间起算，不立即判失败。
                run = run.withStopRequestedAt(now, now);
                runRepository.update(run);
                changed = true;
            }
            if (run.stopRequestedAt().isBefore(now.minus(STOPPING_TIMEOUT))) {
                String message = "停止超时（" + STOPPING_TIMEOUT.toMinutes()
                        + " 分钟未收敛），已判为失败；作业可能仍在 Flink 运行，jobId=" + run.jobId();
                FlinkSqlRunRecord failed = run.copy(null, FlinkSqlRunStatus.FAILED, message,
                        null, null, now, now);
                runRepository.update(failed);
                releaseQuietly(run.id(), "停止超时后收敛为失败，回收专属集群");
                releaseTargetClaimsQuietly(run.taskId());
                auditLogRepository.recordFailure("FLINK_SQL_RUN_FAILED", "flink_sql_run", run.id(),
                        "jobId=" + run.jobId() + ",reason=stop-timeout");
                return true;
            }
        }

        JobStatus status;
        try {
            status = runner.status(run.jobId(), endpoint);
        } catch (RuntimeException e) {
            if (isJobGone(e)) {
                Instant endedAt = Instant.now();
                FlinkSqlRunStatus target = run.status() == FlinkSqlRunStatus.STOPPING
                        ? FlinkSqlRunStatus.CANCELED : FlinkSqlRunStatus.FAILED;
                String message = target == FlinkSqlRunStatus.CANCELED
                        ? "作业在 Flink 中已不存在，已收敛为已取消"
                        : "作业在 Flink 中已不存在，已判为失败，需重新提交";
                FlinkSqlRunRecord lost = run.copy(null, target, message, null,
                        null, endedAt, endedAt);
                runRepository.update(lost);
                releaseQuietly(lost.id(), "作业已不在 Flink，回收专属集群");
                releaseTargetClaimsQuietly(lost.taskId());
                auditLogRepository.recordFailure("FLINK_SQL_RUN_FAILED", "flink_sql_run", lost.id(),
                        "jobId=" + lost.jobId() + ",jobGone=true");
                return true;
            }
            log.warn("查询 Flink SQL 状态失败 run={} jobId={}: {}",
                    run.id(), run.jobId(), safeMessage(e));
            return changed;
        }
        if (status == null) {
            return changed;
        }
        FlinkSqlRunStatus mapped = map(status.state(), run.status());
        String message = describe(run, status, mapped);
        Instant startedAt = run.startedAt() == null && mapped == FlinkSqlRunStatus.RUNNING
                ? (status.startedAt() == null ? now : status.startedAt())
                : run.startedAt();
        Instant endedAt = mapped.terminal()
                ? (status.endedAt() == null ? now : status.endedAt()) : run.endedAt();
        boolean differs = mapped != run.status()
                || !Objects.equals(status.state(), run.flinkState())
                || !Objects.equals(message, run.message())
                || (run.startedAt() == null && mapped == FlinkSqlRunStatus.RUNNING)
                || mapped.terminal();
        if (!differs) {
            return changed;
        }
        FlinkSqlRunRecord updated = run.copy(null, mapped, message, status.state(),
                startedAt, endedAt, now);
        runRepository.update(updated);
        if (mapped.terminal()) {
            releaseQuietly(updated.id(), "运行结束（" + mapped + "），回收专属集群");
            releaseTargetClaimsQuietly(updated.taskId());
        }
        if (mapped == FlinkSqlRunStatus.FAILED && run.status() != FlinkSqlRunStatus.FAILED) {
            auditLogRepository.recordFailure("FLINK_SQL_RUN_FAILED", "flink_sql_run", updated.id(),
                    "jobId=" + updated.jobId() + ",flinkState=" + status.state());
            log.warn("Flink SQL 运行失败 task={} run={} jobId={} flinkState={}",
                    updated.taskId(), updated.id(), updated.jobId(), status.state());
        }
        return true;
    }

    /** 终态运行若因释放失败仍占着专属集群，后续巡检继续回收；只处理 Flink SQL 自己的运行。 */
    private void retryTerminalReleases() {
        List<ClusterInstance> instances;
        try {
            instances = dedicatedClusters.activeInstances();
        } catch (RuntimeException e) {
            log.warn("读取活跃专属集群失败，将在下一轮重试：{}", safeMessage(e));
            return;
        }
        if (instances == null) {
            return;
        }
        for (ClusterInstance instance : instances) {
            if (instance.runId() == null || instance.runId().isBlank()) {
                continue;
            }
            try {
                runRepository.findById(instance.runId())
                        .filter(run -> run.status().terminal())
                        .ifPresent(run -> releaseQuietly(run.id(), "终态运行补释放专属集群"));
            } catch (RuntimeException e) {
                log.warn("重试释放 Flink SQL 专属集群失败 cluster={}: {}",
                        instance.id(), safeMessage(e));
            }
        }
    }

    static FlinkSqlRunStatus map(String flinkState, FlinkSqlRunStatus current) {
        if (flinkState == null) {
            return current;
        }
        return switch (flinkState.toUpperCase()) {
            case "FINISHED" -> current == FlinkSqlRunStatus.STOPPING
                    ? FlinkSqlRunStatus.STOPPED : FlinkSqlRunStatus.FINISHED;
            case "CANCELED" -> FlinkSqlRunStatus.CANCELED;
            case "FAILED" -> FlinkSqlRunStatus.FAILED;
            case "CANCELLING" -> FlinkSqlRunStatus.STOPPING;
            case "CREATED", "INITIALIZING", "RESTARTING", "RUNNING", "RECONCILING" ->
                    current == FlinkSqlRunStatus.STOPPING
                            ? FlinkSqlRunStatus.STOPPING : FlinkSqlRunStatus.RUNNING;
            default -> current;
        };
    }

    private String describe(FlinkSqlRunRecord run, JobStatus status, FlinkSqlRunStatus mapped) {
        if (mapped == FlinkSqlRunStatus.FAILED) {
            String cause = rootCauseOrNull(run);
            return "Flink 状态：" + status.state() + (cause == null ? "" : "：" + cause);
        }
        if (mapped == FlinkSqlRunStatus.RUNNING && "RESTARTING".equalsIgnoreCase(status.state())) {
            String cause = rootCauseOrNull(run);
            return "集群侧重启中（Flink: RESTARTING）" + (cause == null ? "" : "：" + cause);
        }
        if (mapped == FlinkSqlRunStatus.RUNNING
                && "RESTARTING".equalsIgnoreCase(run.flinkState())) {
            return "作业已恢复运行（Flink: RUNNING）";
        }
        if (mapped == FlinkSqlRunStatus.STOPPING
                && run.status() != FlinkSqlRunStatus.STOPPING) {
            return "集群正在取消作业（Flink: " + status.state() + "）";
        }
        return run.message();
    }

    private String rootCauseOrNull(FlinkSqlRunRecord run) {
        ClusterEndpoint endpoint = run.endpoint();
        if (endpoint == null) {
            return null;
        }
        try {
            return runner.rootCause(run.jobId(), endpoint)
                    .map(cause -> FlinkSqlSecretRedactor.tail(
                            FlinkSqlSecretRedactor.redact(cause), 400))
                    .orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private ApiException stopRejected(String runId, String jobId, ApiException e) {
        auditLogRepository.recordFailure("FLINK_SQL_RUN_REJECT", "flink_sql_run", runId,
                "jobId=" + (jobId == null || jobId.isBlank() ? "-" : jobId)
                        + ",code=" + e.code() + ",reason=" + safeMessage(e));
        return e;
    }

    private FlinkSqlRunRecord requireRun(String runId) {
        return runRepository.findById(runId)
                .orElseThrow(() -> ApiException.notFound("Flink SQL 运行不存在：" + runId));
    }

    private static String safeMessage(RuntimeException e) {
        String message = e.getMessage();
        if (message == null || message.isBlank()) {
            message = e.getClass().getSimpleName();
        }
        return FlinkSqlSecretRedactor.tail(FlinkSqlSecretRedactor.redact(message), 500);
    }

    private static boolean isJobGone(Throwable e) {
        Throwable current = e;
        int guard = 0;
        while (current != null && guard++ < 8) {
            if (current instanceof EngineException engineException
                    && engineException.statusCode() == 404) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
