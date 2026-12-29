package com.dataark.server.task.flinksql;

import com.dataark.engine.flink.EngineException;
import com.dataark.engine.flink.JobStatus;
import com.dataark.engine.flinksql.FlinkSqlDraftInput;
import com.dataark.engine.flinksql.FlinkSqlRenderer;
import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.api.ErrorCodes;
import com.dataark.server.common.audit.ActorContext;
import com.dataark.server.common.audit.AuditLogRepository;
import com.dataark.server.config.EngineProperties;
import com.dataark.server.datasource.DataSourceRepository;
import com.dataark.server.engine.cluster.ClusterEndpoint;
import com.dataark.server.engine.cluster.ClusterInstance;
import com.dataark.server.engine.cluster.DedicatedClusterService;
import com.dataark.server.security.EncryptedSecret;
import com.dataark.server.security.SecretCipher;
import com.dataark.server.task.flinksql.FlinkSqlTaskService.StartableVersion;
import com.dataark.server.task.flinksql.dto.FlinkSqlRunView;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Flink SQL 运行生命周期：申请专属集群 → 以真实凭据渲染并提交 → 查询/取消 → 回收。
 *
 * <p>独立性：只读写 {@code flink_sql_run}，不触碰 {@code sync_task_run}、批次 S、保存点或补流；
 * 运行只能使用任务保存的不可变版本，启动前重新执行 T02/T03 校验与独占检查。
 *
 * <p>凭据只在 {@link #start} 的提交路径中解密一次，渲染出的 SQL 只交给运行器写 0600 临时文件；
 * 运行记录、消息、审计、日志与 API 只出现脱敏文本。外部调用（集群申请、SQL Client、REST）
 * 不放在事务里，失败时明确收敛为 FAILED/CANCELED 并尽力回收集群。
 */
@Service
public class FlinkSqlRunService {

    private static final Logger log = LoggerFactory.getLogger(FlinkSqlRunService.class);
    private static final Duration STOPPING_TIMEOUT = Duration.ofMinutes(10);

    private final FlinkSqlTaskService taskService;
    private final FlinkSqlTaskRepository taskRepository;
    private final FlinkSqlRunRepository runRepository;
    private final DedicatedClusterService dedicatedClusters;
    private final FlinkSqlJobRunner runner;
    private final DataSourceRepository dataSourceRepository;
    private final SecretCipher secretCipher;
    private final AuditLogRepository auditLogRepository;
    private final EngineProperties engine;

    public FlinkSqlRunService(FlinkSqlTaskService taskService,
                              FlinkSqlTaskRepository taskRepository,
                              FlinkSqlRunRepository runRepository,
                              DedicatedClusterService dedicatedClusters,
                              FlinkSqlJobRunner runner,
                              DataSourceRepository dataSourceRepository,
                              SecretCipher secretCipher,
                              AuditLogRepository auditLogRepository,
                              EngineProperties engine) {
        this.taskService = taskService;
        this.taskRepository = taskRepository;
        this.runRepository = runRepository;
        this.dedicatedClusters = dedicatedClusters;
        this.runner = runner;
        this.dataSourceRepository = dataSourceRepository;
        this.secretCipher = secretCipher;
        this.auditLogRepository = auditLogRepository;
        this.engine = engine;
    }

    // ------------------------------------------------------------------ 启动

    public FlinkSqlRunView start(String taskId) {
        // 先用任务服务确认任务存在（404），再检查并发与执行能力，最后做昂贵重验。
        taskService.get(taskId);
        StartableVersion startable;
        try {
            if (runRepository.findActive(taskId).isPresent()) {
                throw new ApiException(HttpStatus.CONFLICT, ErrorCodes.FLINK_SQL_TASK_ACTIVE_RUN,
                        "该 Flink SQL 任务已有活跃运行；请先停止后再启动");
            }
            if (!dedicatedClusters.enabled()) {
                throw new ApiException(HttpStatus.CONFLICT, ErrorCodes.FLINK_SQL_DEDICATED_DISABLED,
                        "Flink SQL 运行只支持专属 Flink 集群，但当前未启用专属集群能力"
                                + "（dataark.engine.dedicated.enabled=false）；请联系管理员开启，"
                                + "首期不提供共享集群降级或排队");
            }
            runner.requireReady();
            startable = taskService.prepareStart(taskId);
            if (startable.evaluation().input() == null || startable.spec().queryModel() == null) {
                throw new ApiException(HttpStatus.CONFLICT, ErrorCodes.FLINK_SQL_UNVERIFIED,
                        "已保存版本缺少可执行的查询模型或元数据，不能启动");
            }
            Optional<String> capacity = dedicatedClusters.capacityProblem();
            if (capacity.isPresent()) {
                throw new ApiException(HttpStatus.CONFLICT, ErrorCodes.FLINK_SQL_DEDICATED_CAPACITY,
                        capacity.get() + "；首期不排队，未创建集群或提交作业");
            }
        } catch (ApiException e) {
            auditLogRepository.recordFailure("FLINK_SQL_RUN_REJECT", "flink_sql_task", taskId,
                    "task=" + taskId + ",code=" + e.code() + ",reason=" + safeMessage(e));
            throw e;
        } catch (RuntimeException e) {
            String message = safeMessage(e);
            auditLogRepository.recordFailure("FLINK_SQL_RUN_REJECT", "flink_sql_task", taskId,
                    "task=" + taskId + ",code=INTERNAL_ERROR,reason=" + message);
            throw e;
        }
        FlinkSqlTaskSpecDocument spec = startable.spec();

        Instant now = Instant.now();
        String runId = "fsqlrun_" + randomSuffix();
        String jobName = "dataark-flink-sql-" + taskId + "-v" + startable.version().version()
                + "-" + runId;
        FlinkSqlRunRecord run = new FlinkSqlRunRecord(
                runId, taskId, startable.version().version(), null, jobName,
                FlinkSqlRunStatus.SUBMITTING, "SUBMIT", 1, "已受理，正在申请专属集群", null,
                null, null, null, null, ActorContext.current(), now, null, null, now);
        runRepository.insert(run);
        auditLogRepository.record("FLINK_SQL_RUN_START", "flink_sql_run", runId,
                "task=" + taskId + ",version=" + run.taskVersion() + ",jobName=" + jobName
                        + ",phase=accepted");

        ClusterInstance cluster;
        ClusterEndpoint endpoint;
        try {
            endpoint = dedicatedClusters.acquire(taskId, run.taskVersion(), runId, 1);
            cluster = dedicatedClusters.findByRun(runId)
                    .orElseThrow(() -> new IllegalStateException("专属集群实例未登记：" + runId));
            run = run.withCluster(cluster.id(), endpoint);
            runRepository.update(run);
        } catch (RuntimeException e) {
            String message = safeMessage(e);
            FlinkSqlRunRecord failed = run.copy(null, FlinkSqlRunStatus.FAILED, message, null,
                    null, Instant.now(), Instant.now());
            runRepository.update(failed);
            releaseQuietly(runId, "专属集群申请失败，回收可能已创建的实例");
            auditLogRepository.recordFailure("FLINK_SQL_RUN_START", "flink_sql_run", runId,
                    "task=" + taskId + ",version=" + run.taskVersion() + ",phase=cluster,reason="
                            + message);
            if (e instanceof ApiException api) {
                if (isCapacityConflict(api)) {
                    throw new ApiException(HttpStatus.CONFLICT,
                            ErrorCodes.FLINK_SQL_DEDICATED_CAPACITY,
                            api.getMessage() + "；首期不排队，未创建集群或提交作业");
                }
                throw api;
            }
            throw new ApiException(HttpStatus.CONFLICT, ErrorCodes.FLINK_SQL_SUBMIT_FAILED,
                    "申请专属集群失败：" + message);
        }

        String sourcePassword = null;
        String sinkPassword = null;
        try {
            EncryptedSecret sourceSecret = dataSourceRepository.findSecret(spec.sourceDatasourceId())
                    .orElseThrow(() -> ApiException.conflict("源数据源尚未保存密码"));
            EncryptedSecret sinkSecret = dataSourceRepository.findSecret(spec.sinkDatasourceId())
                    .orElseThrow(() -> ApiException.conflict("目标数据源尚未保存密码"));
            sourcePassword = secretCipher.decrypt(spec.sourceDatasourceId(), sourceSecret);
            sinkPassword = secretCipher.decrypt(spec.sinkDatasourceId(), sinkSecret);

            FlinkSqlDraftInput savedInput = startable.evaluation().input();
            String labelPrefix = spec.labelPrefix() + "-r" + runId.substring(runId.length() - 8);
            FlinkSqlDraftInput runInput = new FlinkSqlDraftInput(
                    savedInput.sqlText(), savedInput.left(), savedInput.right(), savedInput.target(),
                    savedInput.sourceDatasource(), savedInput.sinkDatasource(),
                    spec.leftServerId(), spec.rightServerId(), labelPrefix);
            List<String> executable = FlinkSqlRenderer.renderExecutableStatements(
                    spec.queryModel(), runInput, sourcePassword, sinkPassword);
            String sql = sqlWithCheckpoint(executable, jobName);

            Path flinkLibDir = Path.of(cluster.stateDir()).resolve("lib");
            FlinkSqlJobRunner.SubmittedJob submitted = runner.submit(
                    sql, jobName, endpoint, flinkLibDir);
            FlinkSqlRunRecord running = run.copy(submitted.jobId(), FlinkSqlRunStatus.RUNNING,
                    "已提交到专属集群，等待作业运行", null, Instant.now(), null, Instant.now());
            runRepository.update(running);
            auditLogRepository.record("FLINK_SQL_RUN_START", "flink_sql_run", runId,
                    "task=" + taskId + ",version=" + run.taskVersion()
                            + ",jobId=" + submitted.jobId() + ",jobName=" + jobName);
            return FlinkSqlRunView.from(running, startable.task().name());
        } catch (RuntimeException e) {
            String message = safeMessage(e, sourcePassword, sinkPassword);
            FlinkSqlRunRecord failed = run.copy(null, FlinkSqlRunStatus.FAILED,
                    "提交失败：" + message, null, null, Instant.now(), Instant.now());
            runRepository.update(failed);
            releaseQuietly(runId, "Flink SQL 提交失败，回收专属集群");
            auditLogRepository.recordFailure("FLINK_SQL_RUN_START", "flink_sql_run", runId,
                    "task=" + taskId + ",version=" + run.taskVersion() + ",phase=submit,reason="
                            + message);
            log.warn("Flink SQL 提交失败 task={} run={}: {}", taskId, runId, message);
            return FlinkSqlRunView.from(failed, startable.task().name());
        }
    }

    // ------------------------------------------------------------------ 查询

    public List<FlinkSqlRunView> list(String taskId) {
        FlinkSqlTaskViewName task = taskNameOf(taskId);
        return runRepository.findByTask(taskId).stream()
                .map(this::refreshState)
                .map(run -> FlinkSqlRunView.from(run, task.name()))
                .toList();
    }

    public FlinkSqlRunView get(String runId) {
        FlinkSqlRunRecord run = requireRun(runId);
        FlinkSqlRunRecord refreshed = refreshState(run);
        return FlinkSqlRunView.from(refreshed, taskNameOf(refreshed.taskId()).name());
    }

    // ------------------------------------------------------------------ 停止

    public FlinkSqlRunView stop(String runId) {
        FlinkSqlRunRecord run = requireRun(runId);
        String taskName = taskNameOf(run.taskId()).name();
        if (run.status().terminal()) {
            return FlinkSqlRunView.from(run, taskName);
        }
        if (run.status() == FlinkSqlRunStatus.STOPPING) {
            // 幂等：已进入停止中，不再重复取消；仅刷新并推动收敛
            return FlinkSqlRunView.from(refreshState(run), taskName);
        }
        if (run.jobId() == null || run.jobId().isBlank()) {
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
                FlinkSqlRunRecord canceled = run.copy(null, FlinkSqlRunStatus.CANCELED,
                        "作业在 Flink 中已不存在，已收敛为已取消", null,
                        null, Instant.now(), Instant.now());
                runRepository.update(canceled);
                releaseQuietly(runId, "取消时作业已不存在，回收专属集群");
                auditLogRepository.record("FLINK_SQL_RUN_STOP", "flink_sql_run", runId,
                        "jobId=" + run.jobId() + ",jobGone=true");
                return FlinkSqlRunView.from(canceled, taskName);
            }
            auditLogRepository.recordFailure("FLINK_SQL_RUN_STOP", "flink_sql_run", runId,
                    "jobId=" + run.jobId() + ",mode=cancel,error=" + safeMessage(e));
            throw e;
        }
        FlinkSqlRunRecord stopping = run.copy(null, FlinkSqlRunStatus.STOPPING,
                "已请求取消（不生成保存点），等待专属集群收敛", null, null, null, Instant.now());
        runRepository.update(stopping);
        auditLogRepository.record("FLINK_SQL_RUN_STOP", "flink_sql_run", runId,
                "jobId=" + run.jobId() + ",mode=cancel");
        FlinkSqlRunRecord refreshed = refreshState(stopping);
        return FlinkSqlRunView.from(refreshed, taskName);
    }

    private ApiException stopRejected(String runId, String jobId, ApiException e) {
        auditLogRepository.recordFailure("FLINK_SQL_RUN_REJECT", "flink_sql_run", runId,
                "jobId=" + (jobId == null || jobId.isBlank() ? "-" : jobId)
                        + ",code=" + e.code() + ",reason=" + safeMessage(e));
        return e;
    }

    private static boolean isCapacityConflict(ApiException e) {
        if (!ErrorCodes.CONFLICT.equals(e.code()) || e.getMessage() == null) {
            return false;
        }
        return e.getMessage().contains("专属集群数量已达上限")
                || e.getMessage().contains("专属集群内存不足");
    }

    // ------------------------------------------------------------------ 状态机

    private FlinkSqlRunRecord refreshState(FlinkSqlRunRecord run) {
        if (run.status().terminal() || run.jobId() == null || run.jobId().isBlank()) {
            return run;
        }
        ClusterEndpoint endpoint = run.endpoint();
        if (endpoint == null) {
            return run;
        }
        if (run.status() == FlinkSqlRunStatus.STOPPING) {
            Instant stopAt = auditLogRepository.lastStopRequestedAt(run.id());
            if (stopAt != null && stopAt.isBefore(Instant.now().minus(STOPPING_TIMEOUT))) {
                String message = "停止超时（" + STOPPING_TIMEOUT.toMinutes()
                        + " 分钟未收敛），已判为失败；作业可能仍在 Flink 运行，jobId=" + run.jobId();
                FlinkSqlRunRecord failed = run.copy(null, FlinkSqlRunStatus.FAILED, message, null,
                        null, Instant.now(), Instant.now());
                runRepository.update(failed);
                releaseQuietly(run.id(), "停止超时后收敛为失败，回收专属集群");
                auditLogRepository.recordFailure("FLINK_SQL_RUN_FAILED", "flink_sql_run", run.id(),
                        "jobId=" + run.jobId() + ",reason=stop-timeout");
                return failed;
            }
        }
        JobStatus status;
        try {
            status = runner.status(run.jobId(), endpoint);
        } catch (RuntimeException e) {
            if (isJobGone(e)) {
                FlinkSqlRunStatus target = run.status() == FlinkSqlRunStatus.STOPPING
                        ? FlinkSqlRunStatus.CANCELED : FlinkSqlRunStatus.FAILED;
                String message = target == FlinkSqlRunStatus.CANCELED
                        ? "作业在 Flink 中已不存在，已收敛为已取消"
                        : "作业在 Flink 中已不存在，已判为失败，需重新提交";
                FlinkSqlRunRecord lost = run.copy(null, target, message, null,
                        null, Instant.now(), Instant.now());
                runRepository.update(lost);
                releaseQuietly(lost.id(), "作业已不在 Flink，回收专属集群");
                auditLogRepository.recordFailure("FLINK_SQL_RUN_FAILED", "flink_sql_run", lost.id(),
                        "jobId=" + lost.jobId() + ",jobGone=true");
                return lost;
            }
            log.warn("查询 Flink SQL 状态失败 run={} jobId={}: {}",
                    run.id(), run.jobId(), safeMessage(e));
            return run;
        }
        if (status == null) {
            return run;
        }
        FlinkSqlRunStatus mapped = map(status.state(), run.status());
        String message = describe(run, status, mapped);
        Instant startedAt = run.startedAt() == null && mapped == FlinkSqlRunStatus.RUNNING
                ? (status.startedAt() == null ? Instant.now() : status.startedAt())
                : run.startedAt();
        Instant endedAt = mapped.terminal()
                ? (status.endedAt() == null ? Instant.now() : status.endedAt()) : run.endedAt();
        FlinkSqlRunRecord updated = run.copy(null, mapped, message, status.state(),
                startedAt, endedAt, Instant.now());
        runRepository.update(updated);
        if (mapped.terminal()) {
            releaseQuietly(updated.id(), "运行结束（" + mapped + "），回收专属集群");
        }
        if (mapped == FlinkSqlRunStatus.FAILED && run.status() != FlinkSqlRunStatus.FAILED) {
            auditLogRepository.recordFailure("FLINK_SQL_RUN_FAILED", "flink_sql_run", updated.id(),
                    "jobId=" + updated.jobId() + ",flinkState=" + status.state());
            log.warn("Flink SQL 运行失败 task={} run={} jobId={} flinkState={}",
                    updated.taskId(), updated.id(), updated.jobId(), status.state());
        }
        return updated;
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

    // ------------------------------------------------------------------ 渲染辅助

    /**
     * SQL 级 checkpoint 配置：间隔沿用平台设置（默认 30s，显式关闭则不注入），
     * 目录由专属集群 flink-conf 继承（见 ProcessClusterProvisioner），不在此覆盖；
     * 并行度固定 1，exactly-once 与保留数沿用平台值。
     */
    private String sqlWithCheckpoint(List<String> executable, String jobName) {
        StringBuilder sql = new StringBuilder();
        sql.append("SET 'pipeline.name' = '")
                .append(sqlLiteral(jobName)).append("';\n");
        sql.append("SET 'parallelism.default' = '1';\n");
        String interval = engine.checkpointIntervalOrNull();
        if (interval != null) {
            sql.append("SET 'execution.checkpointing.interval' = '")
                    .append(sqlLiteral(interval)).append("';\n");
            sql.append("SET 'execution.checkpointing.mode' = 'EXACTLY_ONCE';\n");
            sql.append("SET 'execution.checkpointing.num-retained' = '")
                    .append(engine.checkpointsRetained()).append("';\n");
        }
        sql.append("\n");
        sql.append(String.join(";\n\n", executable)).append(";\n");
        return sql.toString();
    }

    private FlinkSqlRunRecord requireRun(String runId) {
        return runRepository.findById(runId)
                .orElseThrow(() -> ApiException.notFound("Flink SQL 运行不存在：" + runId));
    }

    private FlinkSqlTaskViewName taskNameOf(String taskId) {
        return taskRepository.findById(taskId)
                .map(task -> new FlinkSqlTaskViewName(task.name()))
                .orElseThrow(() -> ApiException.notFound("Flink SQL 任务不存在：" + taskId));
    }

    private void releaseQuietly(String runId, String reason) {
        try {
            dedicatedClusters.releaseByRun(runId, reason);
        } catch (RuntimeException e) {
            log.warn("回收 Flink SQL 专属集群失败 run={}: {}", runId, safeMessage(e));
        }
    }

    private static String safeMessage(RuntimeException e, String... secrets) {
        String message = e.getMessage();
        if (message == null || message.isBlank()) {
            message = e.getClass().getSimpleName();
        }
        return FlinkSqlSecretRedactor.tail(
                FlinkSqlSecretRedactor.redact(message, secrets), 500);
    }

    private static String sqlLiteral(String value) {
        return value.replace("'", "''");
    }

    private static String randomSuffix() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 16);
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

    private record FlinkSqlTaskViewName(String name) {
    }
}
