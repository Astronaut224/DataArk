package com.dataark.server.task.flinksql;

import com.dataark.engine.flinksql.FlinkSqlDraftInput;
import com.dataark.engine.flinksql.FlinkSqlExecutionPlan;
import com.dataark.engine.flinksql.FlinkSqlRuntimeSettings;
import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.api.ErrorCodes;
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
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Flink SQL 运行入口：启动编排与只读查询。
 *
 * <p>运行状态推进、停止超时、终态回收与重试属于 {@link FlinkSqlRunLifecycle}；这里的列表/详情
 * 只读，不再在查询时顺手刷新或释放资源。启动仍负责申请专属集群、解密凭据、渲染并提交。
 */
@Service
public class FlinkSqlRunService {

    private static final Logger log = LoggerFactory.getLogger(FlinkSqlRunService.class);

    private final FlinkSqlTaskService taskService;
    private final FlinkSqlTaskRepository taskRepository;
    private final FlinkSqlRunRepository runRepository;
    private final DedicatedClusterService dedicatedClusters;
    private final FlinkSqlJobRunner runner;
    private final DataSourceRepository dataSourceRepository;
    private final SecretCipher secretCipher;
    private final AuditLogRepository auditLogRepository;
    private final EngineProperties engine;
    private final FlinkSqlRunLifecycle lifecycle;

    public FlinkSqlRunService(FlinkSqlTaskService taskService,
                              FlinkSqlTaskRepository taskRepository,
                              FlinkSqlRunRepository runRepository,
                              DedicatedClusterService dedicatedClusters,
                              FlinkSqlJobRunner runner,
                              DataSourceRepository dataSourceRepository,
                              SecretCipher secretCipher,
                              AuditLogRepository auditLogRepository,
                              EngineProperties engine,
                              FlinkSqlRunLifecycle lifecycle) {
        this.taskService = taskService;
        this.taskRepository = taskRepository;
        this.runRepository = runRepository;
        this.dedicatedClusters = dedicatedClusters;
        this.runner = runner;
        this.dataSourceRepository = dataSourceRepository;
        this.secretCipher = secretCipher;
        this.auditLogRepository = auditLogRepository;
        this.engine = engine;
        this.lifecycle = lifecycle;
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

        FlinkSqlRunRecord run = lifecycle.beginSubmission(taskId, startable.version().version());
        String runId = run.id();
        String jobName = run.jobName();
        FlinkSqlDraftInput savedInput = startable.evaluation().input();
        String labelPrefix = spec.labelPrefix() + "-r" + runId.substring(runId.length() - 8);
        FlinkSqlDraftInput runInput = new FlinkSqlDraftInput(
                savedInput.sqlText(), savedInput.left(), savedInput.right(), savedInput.target(),
                savedInput.sourceDatasource(), savedInput.sinkDatasource(),
                spec.leftServerId(), spec.rightServerId(), labelPrefix);
        FlinkSqlRuntimeSettings settings = new FlinkSqlRuntimeSettings(
                jobName, engine.checkpointIntervalOrNull(), FlinkSqlRuntimeSettings.EXACTLY_ONCE,
                engine.checkpointsRetained(), 1);
        FlinkSqlExecutionPlan plan;
        try {
            plan = FlinkSqlExecutionPlan.of(spec.queryModel(), runInput, settings);
        } catch (RuntimeException e) {
            String message = safeMessage(e);
            lifecycle.failSubmission(run, "执行计划构造失败：" + message, "plan",
                    "执行计划构造失败，回收可能已创建的实例");
            throw new ApiException(HttpStatus.CONFLICT, ErrorCodes.FLINK_SQL_SUBMIT_FAILED,
                    "执行计划构造失败：" + message);
        }

        ClusterInstance cluster;
        ClusterEndpoint endpoint;
        try {
            // SQL Client 的 FLINK_LIB_DIR 需要 mysql/doris connector；
            // CDC/ETL 集群不能把 connector 放进 lib（父类加载器会抢先加载并产生类冲突）。
            endpoint = dedicatedClusters.acquire(taskId, run.taskVersion(), runId, 1,
                    settings.checkpointsRetained(), true);
            cluster = dedicatedClusters.findByRun(runId)
                    .orElseThrow(() -> new IllegalStateException("专属集群实例未登记：" + runId));
            run = lifecycle.bindCluster(run, cluster, endpoint);
        } catch (RuntimeException e) {
            String message = safeMessage(e);
            lifecycle.failSubmission(run, message, "cluster",
                    "专属集群申请失败，回收可能已创建的实例");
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

            String sql = plan.submitSql(sourcePassword, sinkPassword);

            Path flinkLibDir = Path.of(cluster.stateDir()).resolve("lib");
            FlinkSqlJobRunner.SubmittedJob submitted = runner.submit(
                    sql, jobName, endpoint, flinkLibDir);
            FlinkSqlRunRecord running = lifecycle.markRunning(run, submitted.jobId());
            return FlinkSqlRunView.from(running, startable.task().name());
        } catch (RuntimeException e) {
            String message = safeMessage(e, sourcePassword, sinkPassword);
            FlinkSqlRunRecord failed = lifecycle.failSubmission(run, "提交失败：" + message,
                    "submit", "Flink SQL 提交失败，回收专属集群");
            log.warn("Flink SQL 提交失败 task={} run={}: {}", taskId, runId, message);
            return FlinkSqlRunView.from(failed, startable.task().name());
        }
    }

    // ------------------------------------------------------------------ 查询/停止

    /** 只读视图：状态由后台巡检或停止动作推进，读取本身不再访问 Flink。 */
    public List<FlinkSqlRunView> list(String taskId) {
        FlinkSqlTaskViewName task = taskNameOf(taskId);
        return runRepository.findByTask(taskId).stream()
                .map(run -> FlinkSqlRunView.from(run, task.name()))
                .toList();
    }

    public FlinkSqlRunView get(String runId) {
        FlinkSqlRunRecord run = requireRun(runId);
        return FlinkSqlRunView.from(run, taskNameOf(run.taskId()).name());
    }

    public FlinkSqlRunView stop(String runId) {
        FlinkSqlRunRecord run = lifecycle.requestStop(runId);
        return FlinkSqlRunView.from(run, taskNameOf(run.taskId()).name());
    }

    private static boolean isCapacityConflict(ApiException e) {
        if (!ErrorCodes.CONFLICT.equals(e.code()) || e.getMessage() == null) {
            return false;
        }
        return e.getMessage().contains("专属集群数量已达上限")
                || e.getMessage().contains("专属集群内存不足");
    }

    // ------------------------------------------------------------------ 渲染辅助

    private FlinkSqlRunRecord requireRun(String runId) {
        return runRepository.findById(runId)
                .orElseThrow(() -> ApiException.notFound("Flink SQL 运行不存在：" + runId));
    }

    private FlinkSqlTaskViewName taskNameOf(String taskId) {
        return taskRepository.findById(taskId)
                .map(task -> new FlinkSqlTaskViewName(task.name()))
                .orElseThrow(() -> ApiException.notFound("Flink SQL 任务不存在：" + taskId));
    }

    private static String safeMessage(RuntimeException e, String... secrets) {
        String message = e.getMessage();
        if (message == null || message.isBlank()) {
            message = e.getClass().getSimpleName();
        }
        return FlinkSqlSecretRedactor.tail(
                FlinkSqlSecretRedactor.redact(message, secrets), 500);
    }

    private record FlinkSqlTaskViewName(String name) {
    }
}
