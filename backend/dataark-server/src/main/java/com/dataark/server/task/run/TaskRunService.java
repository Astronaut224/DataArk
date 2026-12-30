package com.dataark.server.task.run;

import com.dataark.engine.pipeline.FlinkCdcYamlGenerator;
import com.dataark.engine.spec.TaskSpec;
import com.dataark.engine.spec.TaskSpecException;
import com.dataark.engine.spec.TaskSpecValidator;
import com.dataark.engine.spec.TableTransform;
import com.dataark.engine.spec.TableTransforms;
import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.audit.AuditLogRepository;
import com.dataark.server.backfill.BackfillJobRecord;
import com.dataark.server.backfill.BackfillRepository;
import com.dataark.server.config.EngineProperties;
import com.dataark.server.engine.EngineSettings;
import com.dataark.server.metadata.ColumnInfo;
import com.dataark.server.metadata.MetadataService;
import com.dataark.server.metadata.TableSchema;import com.dataark.server.engine.EngineSettingsService;
import com.dataark.server.datasource.DataSourceRecord;
import com.dataark.server.datasource.DataSourceRepository;
import com.dataark.server.datasource.SourceTimeZones;
import com.dataark.server.security.EncryptedSecret;
import com.dataark.server.security.SecretCipher;
import com.dataark.server.task.TaskRecord;
import com.dataark.server.task.TaskService;
import com.dataark.server.task.TaskSpecAssembler;
import com.dataark.server.task.WriteConcurrency;
import com.dataark.server.task.dto.RunView;
import com.dataark.server.engine.cluster.ClusterEndpoint;
import com.dataark.server.engine.cluster.DedicatedClusterService;
import com.dataark.server.task.engine.CdcEngineClient;
import com.dataark.server.task.engine.SavepointPaths;
import com.dataark.server.task.spec.ColumnMapping;
import com.dataark.server.task.spec.TableRouteSpec;
import com.dataark.server.task.spec.TaskSpecDocument;
import com.dataark.engine.flink.ClusterOverview;
import com.dataark.engine.flink.ClusterResources;
import com.dataark.engine.flink.CheckpointStatus;
import com.dataark.engine.flink.JobStatus;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Locale;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 任务运行编排（T006）：提交 → 状态 → 停止/取消 → 从保存点恢复。
 *
 * <p>安全与正确性约束：
 * <ul>
 *   <li>真实密码只在提交瞬间解密，写入**权限 600 的临时 YAML**，提交后立即删除；</li>
 *   <li>未配置引擎时明确拒绝（409），不产生半真半假的 run；</li>
 *   <li>同一任务最多一个活跃 run（数据库部分唯一索引兜底）；</li>
 *   <li>提交前做 server-id 冲突检测，避免两个任务抢同一个 MySQL server-id；</li>
 *   <li>run 的 message 只保存脱敏输出尾部。</li>
 * </ul>
 */
@Service
public class TaskRunService {

    private static final Logger log = LoggerFactory.getLogger(TaskRunService.class);

    private final RunRepository runRepository;
    private final TaskService taskService;
    private final DataSourceRepository datasourceRepository;
    private final SecretCipher secretCipher;
    private final TaskSpecAssembler assembler;
    private final CdcEngineClient engineClient;
    /** S1 安全网配置（默认关闭）。故意用独立配置 bean，不给 16 字段的 EngineProperties 再加列。 */
    private final JmMetaspaceGuardProperties metaspaceGuard;
    private final AuditLogRepository auditLogRepository;
    private final EngineProperties properties;
    private final EngineSettingsService engineSettings;
    private final MetadataService metadataService;
    private final BackfillRepository backfillRepository;
    private final SavepointService savepointService;
    private final RunMetricSampleRepository sampleRepository;
    private final MetricsCollectionHealth metricsHealth;
    private final RunCheckpointRepository checkpointRepository;
    /** ADR-0057 / B69：记录「作业从 Flink 消失」这一事实，供恢复候选查询使用。 */
    private final RunLostRepository lostRepository;
    /**
     * S1 方案 A：每作业专属集群（ADR-0062）。默认关闭，
     * 关闭时下面所有分支都不会被走到（共享路径字节级不变）。
     */
    private final DedicatedClusterService dedicatedClusters;
    /**
     * 并行度护栏（临时安全网）：并行度 &gt; 1 时增量会静默丢失（2026-12-12 实测，5 组对照）。
     * 这里拦的是**已存在的历史任务**——它们建任务时还没有这条校验，不拦就会继续丢数据。
     */
    private final com.dataark.server.task.run.ParallelismGuardProperties parallelismGuard;

    public TaskRunService(
            RunRepository runRepository,
            TaskService taskService,
            DataSourceRepository datasourceRepository,
            SecretCipher secretCipher,
            TaskSpecAssembler assembler,
            CdcEngineClient engineClient,
            JmMetaspaceGuardProperties metaspaceGuard,
            AuditLogRepository auditLogRepository,
            EngineProperties properties,
            EngineSettingsService engineSettings,
            MetadataService metadataService,
            BackfillRepository backfillRepository,
            SavepointService savepointService,
            RunMetricSampleRepository sampleRepository,
            MetricsCollectionHealth metricsHealth,
            RunCheckpointRepository checkpointRepository,
            RunLostRepository lostRepository,
            DedicatedClusterService dedicatedClusters,
            com.dataark.server.task.run.ParallelismGuardProperties parallelismGuard) {
        this.runRepository = runRepository;
        this.taskService = taskService;
        this.datasourceRepository = datasourceRepository;
        this.secretCipher = secretCipher;
        this.assembler = assembler;
        this.engineClient = engineClient;
        this.metaspaceGuard = metaspaceGuard;
        this.auditLogRepository = auditLogRepository;
        this.properties = properties;
        this.engineSettings = engineSettings;
        this.metadataService = metadataService;
        this.backfillRepository = backfillRepository;
        this.savepointService = savepointService;
        this.sampleRepository = sampleRepository;
        this.metricsHealth = metricsHealth;
        this.checkpointRepository = checkpointRepository;
        this.lostRepository = lostRepository;
        this.dedicatedClusters = dedicatedClusters;
        this.parallelismGuard = parallelismGuard;
    }

    /**
     * 取该运行所属集群的客户端视图：专属集群的作业只能在自己的 REST 上查/停/取消。
     *
     * <p>为什么按 run 查而不是在内存里缓存：平台重启后内存没了，
     * 但台账（engine_cluster_instance）还在——重启后继续巡检也必须是正确的那个集群。
     */
    private CdcEngineClient clientFor(RunRecord run) {
        if (run == null) {
            return engineClient;
        }
        return dedicatedClusters.findByRun(run.id())
                .map(instance -> engineClient.forCluster(instance.endpoint()))
                .orElse(engineClient);
    }

    // ------------------------------------------------------------------ 查询

    public List<RunView> list(String taskId) {
        TaskRecord task = taskService.require(taskId);
        return runRepository.findByTask(taskId).stream()
                .map(run -> toView(run, task.name()))
                .toList();
    }

    public RunView get(String runId) {
        RunRecord run = requireRun(runId);
        return toView(run, taskName(run.taskId()));
    }

    /** 刷新单个 run：读 Flink REST 最新状态并落库（终态不再查询）。 */
    public RunView refresh(String runId) {
        RunRecord run = requireRun(runId);
        return toView(refreshState(run), taskName(run.taskId()));
    }

    /** 当前所有活跃 run（不访问 Flink，供列表页做状态标记）。 */
    public List<RunView> listActive() {
        return runRepository.findActiveAll().stream()
                .map(run -> toView(run, taskName(run.taskId())))
                .toList();
    }

    /**
     * 巡检所有活跃 run，返回**状态真的发生变化**的条数（B18，供定时任务记日志）。
     *
     * <p>与 {@link #refreshActive()} 的区别：那个返回列表给前端，这个只关心"有没有变化"，
     * 用于避免每 30 秒刷一次无用日志。
     */
    /**
     * 采集运行中作业的指标（V0.3.0）。
     *
     * <p>只在 RUNNING 且有 jobId 时采集：排队中/已结束的作业没有实时指标，
     * 硬查只会让 Flink REST 反复 404。
     *
     * <p>失败静默跳过（写 debug 日志）：指标是"锦上添花"，不能因为它让巡检变慢或报错。
     *
     * @return 成功写入的 run 数
     */
    public int collectMetrics() {
        int collected = 0;
        int attempted = 0;
        String lastFailure = null;
        // 采样每 30s 一条：顺手清掉 7 天前的，避免表无限增长（有 sampled_at 索引，代价很小）
        sampleRepository.deleteOlderThan(java.time.Instant.now().minus(java.time.Duration.ofDays(7)));
        for (RunRecord run : runRepository.findActiveAll()) {
            if (run.status() != RunStatus.RUNNING || run.jobId() == null || run.jobId().isBlank()) {
                continue;
            }
            attempted++;
            try {
                var metrics = clientFor(run).jobMetrics(run.jobId());
                if (metrics == null) {
                    // 采不到要说清楚是哪一步：引擎未配置 / REST 不可达 / 指标名不存在
                    log.info("采集作业指标返回空 run={} job={}", run.id(), run.jobId());
                    lastFailure = "引擎未返回指标（作业可能刚启动或 REST 超时）";
                    continue;
                }
                if (metrics.sourceReads() == null && metrics.sinkWrites() == null) {
                    lastFailure = "作业未暴露行数指标";
                    continue;
                }
                runRepository.updateMetrics(run.id(), metrics.sourceReads(), metrics.sinkWrites(),
                        metrics.collectedAt());
                recordSample(run, metrics);
                collected++;
                log.info("采集作业指标成功 run={} sourceReads={} sinkWrites={}",
                        run.id(), metrics.sourceReads(), metrics.sinkWrites());
            } catch (RuntimeException e) {
                lastFailure = e.getMessage();
                log.debug("采集作业指标失败 job={}: {}", run.jobId(), e.getMessage());
            }
        }
        // 健康状态：有采集目标却一条都没成功 → 记一次失败；否则清零
        if (attempted > 0 && collected == 0) {
            metricsHealth.recordFailure(lastFailure == null ? "本轮采集全部失败" : lastFailure);
        } else {
            metricsHealth.recordSuccess(collected);
        }
        return collected;
    }

    /**
     * 采集运行中作业的 checkpoint 状态（V0.3.1）。
     * <p>与 {@link #collectMetrics()} 分开的两个理由：
     * <ol>
     *   <li>两者打的是不同 REST 端点，一个慢不该拖住另一个；</li>
     *   <li>失败语义不同：行数指标取不到只是"没数据"，而 checkpoint 端点 404
     *       表示**作业已经不在集群里**，属于状态事实（由状态巡检收敛，这里不重复判定）。</li>
     * </ol>
     *
     * @return 成功写入的 run 数
     */
    public int collectCheckpoints() {
        int collected = 0;
        for (RunRecord run : runRepository.findActiveAll()) {
            if (run.status() != RunStatus.RUNNING || run.jobId() == null || run.jobId().isBlank()) {
                continue;
            }
            try {
                CheckpointStatus status = clientFor(run).jobCheckpoints(run.jobId());
                if (status == null) {
                    continue;
                }
                checkpointRepository.upsert(run.id(), run.taskId(), status);
                collected++;
                if (status.unhealthy()) {
                    // 失败计数是关键运维信号：只记一条 WARN，不改变运行状态（状态由 Flink 决定）
                    log.warn("作业 checkpoint 状态异常 run={} job={} completed={} failed={}",
                            run.id(), run.jobId(), status.completed(), status.failed());
                }
            } catch (RuntimeException e) {
                // 404 = 作业已被 Flink 遗忘，交给状态巡检收敛；这里只留痕，避免重复写审计
                if (isJobGone(e)) {
                    log.debug("作业已不在 Flink，跳过 checkpoint 采集 run={} job={}", run.id(), run.jobId());
                } else {
                    log.debug("采集 checkpoint 失败 run={} job={}: {}", run.id(), run.jobId(), safeMessage(e));
                }
            }
        }
        return collected;
    }

    /** 某次运行的 checkpoint 视图；没采过返回 {@code available=false} 的占位。 */
    public com.dataark.server.task.dto.CheckpointView checkpointOf(String runId) {
        RunRecord run = requireRun(runId);
        return checkpointRepository.find(runId)
                .map(status -> toCheckpointView(run.id(), run.taskId(), status))
                .orElseGet(() -> com.dataark.server.task.dto.CheckpointView.unavailable(run.id(), run.taskId()));
    }

    /** 任务最近一次运行的 checkpoint 视图（任务详情页用，不必先知道 runId）。 */
    public com.dataark.server.task.dto.CheckpointView latestCheckpointOf(String taskId) {
        taskService.require(taskId);
        return checkpointRepository.findLatestForTask(taskId)
                .map(status -> toCheckpointView(null, taskId, status))
                .orElseGet(() -> com.dataark.server.task.dto.CheckpointView.unavailable(null, taskId));
    }

    /**
     * 任务维度的实时指标（V0.3.2）：处理量 + CDC 延迟 + checkpoint 耗时 + 吞吐趋势。
     *
     * <p>口径与首页总览完全一致（ADR-0049），这里只是把同一个 SQL 加上 {@code task_id} 约束。
     *
     * @param window 时间窗（{@code 1h/24h/7d}）；不传默认 24h。
     *               窗口必须显式回传，否则"处理量 0"会被读成"这个任务从没处理过数据"。
     */
    public com.dataark.server.task.dto.TaskMetricsView metricsOf(String taskId, String window) {
        taskService.require(taskId);
        String w = (window == null || window.isBlank()) ? "24h" : window.trim();
        java.time.Duration span = switch (w) {
            case "1h" -> java.time.Duration.ofHours(1);
            case "7d" -> java.time.Duration.ofDays(7);
            // 未知窗口一律按 24h 处理：宁可给一个默认值，也不要抛 400 让页面整块空掉
            default -> java.time.Duration.ofHours(24);
        };
        Instant since = Instant.now().minus(span);
        if (!sampleRepository.hasSampleSince(taskId, since)) {
            return com.dataark.server.task.dto.TaskMetricsView.unavailable(taskId, w);
        }
        return new com.dataark.server.task.dto.TaskMetricsView(
                taskId,
                w,
                true,
                sampleRepository.sumRowsSince(taskId, since),
                sampleRepository.findLatestLagMs(taskId).orElse(null),
                sampleRepository.findLatestLagAt(taskId).orElse(null),
                sampleRepository.findLatestCheckpointMs(taskId).orElse(null),
                sampleRepository.throughputByHour(taskId, since).stream()
                        .map(p -> new com.dataark.server.task.dto.TaskMetricsView.Point(p.bucket(), p.rows()))
                        .toList());
    }

    /**
     * 有 checkpoint 异常的任务 id（列表页红点用）。
     *
     * <p>只返回 {@code FAILING}（有失败且没成功过，或失败多于成功）的任务：
     * 列表页要的是"需要人看一眼"的信号，不是完整健康报告——完整读数在详情页。
     * 只取每个任务**最近一次运行**的快照，避免历史失败把红点永久点亮。
     */
    public List<String> checkpointAlertTaskIds() {
        return checkpointRepository.findFailingTaskIds();
    }

    private static com.dataark.server.task.dto.CheckpointView toCheckpointView(
            String runId, String taskId, CheckpointStatus s) {
        long completed = s.completed() == null ? 0L : s.completed();
        long failed = s.failed() == null ? 0L : s.failed();
        String health;
        if (completed == 0 && failed == 0) {
            // 作业刚起来、还没跑满一个周期：既不能说健康也不能说失败
            health = "NONE";
        } else if (s.unhealthy()) {
            health = "FAILING";
        } else {
            health = "HEALTHY";
        }
        return new com.dataark.server.task.dto.CheckpointView(
                runId,
                taskId,
                true,
                health,
                s.completed(),
                s.failed(),
                s.restored(),
                s.inProgress(),
                s.total(),
                s.lastId(),
                s.lastSizeBytes(),
                humanBytes(s.lastSizeBytes()),
                s.lastDurationMs(),
                humanDuration(s.lastDurationMs()),
                s.lastCompletedAt(),
                s.externalPath(),
                s.collectedAt());
    }

    /** 字节数转人话（1.8 KB）。放在后端，避免每个前端各写一份还可能不一致。 */
    static String humanBytes(Long bytes) {
        if (bytes == null || bytes < 0) {
            return null;
        }
        if (bytes < 1024) {
            return bytes + " B";
        }
        double kb = bytes / 1024.0;
        if (kb < 1024) {
            return String.format(java.util.Locale.ROOT, "%.1f KB", kb);
        }
        return String.format(java.util.Locale.ROOT, "%.1f MB", kb / 1024.0);
    }

    /** 毫秒转人话（19 ms / 3.8 s）。 */
    static String humanDuration(Long ms) {
        if (ms == null || ms < 0) {
            return null;
        }
        if (ms < 1000) {
            return ms + " ms";
        }
        return String.format(java.util.Locale.ROOT, "%.1f s", ms / 1000.0);
    }

    /**
     * 落一条指标采样（延迟 + 吞吐的基础数据）。
     *
     * <p>增量（rows_delta）在这里算：上一次采样的 source_reads 到这次的差。
     * 首次采样算不出增量就写 NULL——写成 0 会让吞吐曲线在起点出现假的"零处理"。
     */
    private void recordSample(RunRecord run, com.dataark.engine.flink.JobMetrics metrics) {
        Long delta = null;
        if (metrics.sourceReads() != null) {
            Long previous = sampleRepository.findLatest(run.id())
                    .map(RunMetricSampleRepository.Sample::sourceReads)
                    .orElse(null);
            // 作业重启后累计值会归零，差值可能为负：此时按"重新开始计数"处理，不写负数
            if (previous != null && metrics.sourceReads() >= previous) {
                delta = metrics.sourceReads() - previous;
            }
        }
        sampleRepository.insert(new RunMetricSampleRepository.Sample(
                run.id(),
                run.taskId(),
                metrics.collectedAt(),
                metrics.sourceReads(),
                metrics.sinkWrites(),
                delta,
                metrics.cdcLagMs(),
                metrics.checkpointDurationMs(),
                metrics.backpressureMs()));
    }

    public int reconcileActiveStates() {
        int changed = 0;
        for (RunRecord run : runRepository.findActiveAll()) {
            try {
                RunRecord before = run;
                RunRecord after = refreshState(run);
                if (after.status() != before.status()) {
                    changed++;
                }
            } catch (RuntimeException e) {
                // 单个 run 出错不能中断整轮巡检
                log.warn("巡检运行状态失败 run={}: {}", run.id(), e.getMessage());
            }
        }
        return changed;
    }

    /** 刷新所有活跃 run（供前端「刷新」与运维巡检调用）。 */
    public List<RunView> refreshActive() {
        for (RunRecord run : runRepository.findActiveAll()) {
            try {
                refreshState(run);
            } catch (RuntimeException e) {
                log.warn("刷新运行状态失败 run={} jobId={}: {}", run.id(), run.jobId(), e.getMessage());
            }
        }
        return runRepository.findActiveAll().stream()
                .map(run -> toView(run, taskName(run.taskId())))
                .toList();
    }

    // ------------------------------------------------------------------ 提交

    public RunView submit(String taskId, String savepointPath) {
        return launch(taskId, savepointPath, savepointPath == null || savepointPath.isBlank() ? "SUBMIT" : "RESUME");
    }

    public RunView resume(String taskId, String savepointPath) {
        if (savepointPath == null || savepointPath.isBlank()) {
            throw ApiException.badRequest("恢复任务必须提供 savepointPath");
        }
        // B14：**格式错必拦，可达性只提示**。
        //
        // 为什么可达性不拦：平台无法确定 Flink 是本机还是远程（CLI 可 -t remote 提交到远处集群，
        // 也可能是容器里另一个文件系统）。硬拦「本机路径不存在」会把合法部署挡在门外 ——
        // 比漏报更糟。所以把结论写进 run 消息，用户当场就知道这次恢复没有经过内容预检；
        // 而 scheme 写错、裸路径这类**永远是错**的输入，直接 400。
        // §6.3.5 保存点兼容：**结构变更禁止直接 -s 恢复**（列增减/sequence/过滤开关）。
        //
        // 为什么必须拦：保存点里存的是算子状态（含列布局与序列语义）。结构变了再用旧保存点恢复，
        // Flink 可能拒绝、也可能"恢复成功但按旧结构写新表"——后者是静默的数据错位，比启动失败更糟。
        // 判据用"最近一次运行所用的版本 vs 当前版本"：恢复本来就是对刚停的那个任务做的，
        // 若期间改过结构，就必须新建作业重新拉起。
        assertStructureUnchangedForResume(taskId);

        String validated = SavepointPaths.requireValid(savepointPath);
        SavepointPaths.Preflight preflight = SavepointPaths.preflight(validated,
                properties.flinkHome() == null || properties.flinkHome().isBlank()
                        ? null : Path.of(properties.flinkHome()));
        // 本机确认是有效保存点时不打扰用户；否则把预检结论带进消息（含"无法预检"）
        return launch(taskId, validated, "RESUME",
                preflight.checked() && preflight.usable() ? null : preflight.detail());
    }

    /**
     * 恢复前的结构兼容校验（§6.3.5）。
     *
     * <p>只拦"结构级"变更（列增减 / sequence / 过滤开关 / 表移除），
     * 字面量或函数参数这类**同结构**的规则调整允许恢复（但会提示"恢复后按新规则生效"）。
     */
    private void assertStructureUnchangedForResume(String taskId) {
        var task = taskService.require(taskId);
        var runs = runRepository.findByTask(taskId);
        if (runs.isEmpty()) {
            return; // 没有历史运行：无从判断，不拦（首次恢复本来就无法比较）
        }
        int previousVersion = runs.get(0).taskVersion();
        int currentVersion = task.currentVersion();
        if (previousVersion == currentVersion) {
            return;
        }
        com.dataark.server.task.spec.TaskSpecDocument before;
        com.dataark.server.task.spec.TaskSpecDocument after;
        try {
            before = taskService.documentOfVersion(taskId, previousVersion);
            after = taskService.documentOfVersion(taskId, currentVersion);
        } catch (RuntimeException e) {
            throw ApiException.conflict("恢复前无法比较版本结构（v" + previousVersion + " vs v"
                    + currentVersion + "）：" + e.getMessage() + "；为安全起见请新建作业重新拉起");
        }
        var diff = com.dataark.server.task.etl.EtlChangeClassifier.classify(
                before, after, before.sequenceColumn(), after.sequenceColumn());
        if (diff.structural()) {
            throw ApiException.conflict("任务结构在保存点之后变更过（v" + previousVersion + " → v"
                    + currentVersion + "），**不能用该保存点恢复**："
                    + diff.changes().stream()
                            .map(com.dataark.server.task.etl.EtlChangeClassifier.Change::detail)
                            .reduce((left, right) -> left + "；" + right).orElse("结构变更")
                    + "。请新建作业重新拉起（不带 -s）；若只是改了字面量/函数参数，"
                    + "请先把结构改回去再恢复");
        }
        log.info("恢复前结构校验通过（仅规则参数变化）：task={} v{} → v{}：{}",
                taskId, previousVersion, currentVersion, diff.summary());
    }

    /**
     * 提交入口：**先做容量准入**（B01）。
     *
     * <p>三种结果：
     * <ol>
     *   <li>容量够 → 立即提交（SUBMITTING → RUNNING/FAILED）；</li>
     *   <li>容量不够且启用排队 → 落一条 {@code QUEUED} run，由 {@link #drainQueue()} 按先来先服务推进；</li>
     *   <li>容量不够且关闭排队 → 直接 409 并给出具体数字（明确拒绝，而不是让 Flink 报资源错误）。</li>
     * </ol>
     */
    private RunView launch(String taskId, String savepointPath, String trigger) {
        return launch(taskId, savepointPath, trigger, null);
    }

    /**
     * @param preflightNote B14：恢复前的预检结论（null 表示预检通过或不涉及）
     */
    private RunView launch(String taskId, String savepointPath, String trigger, String preflightNote) {
        return launchInternal(taskId, savepointPath, trigger, preflightNote, null);
    }

    /**
     * B04：为「先起后停」切换提交新版本。
     *
     * <p>与普通提交只有两点不同：
     * <ol>
     *   <li>**不**因为「任务已有活跃 run」而拒绝——旧作业正是要保留到新作业稳定之后；</li>
     *   <li>给新 run 打上 {@code switchover_id} 标记，数据库部分唯一索引据此允许两条活跃 run 并存。</li>
     * </ol>
     *
     * <p>容量准入、排队、解密与提交逻辑完全复用：切换不是特权通道，同样要过 slot/内存门槛；
     * 资源不够就排队（旧作业继续跑，仍然没有空窗）。
     */
    public RunView launchForSwitchover(String taskId, String switchoverId) {
        if (switchoverId == null || switchoverId.isBlank()) {
            throw ApiException.badRequest("切换提交缺少 switchover 标识");
        }
        return launchInternal(taskId, null, "SUBMIT", null, switchoverId);
    }

    /** CDC/ETL 启动前检查 Flink SQL 独占声明；拒绝时写脱敏审计。 */
    private void assertNoFlinkSqlTargetClaim(String taskId, int version, String objectType,
                                             String objectId, TaskSpecDocument document) {
        try {
            taskService.assertNoFlinkSqlTargetClaim(document);
        } catch (ApiException e) {
            auditLogRepository.recordFailure("TASK_RUN_REJECT", objectType, objectId,
                    "task=" + taskId + ",version=" + version + ",code=" + e.code()
                            + ",reason=" + safeMessage(e));
            throw e;
        }
    }

    /**
     * @param switchoverId 非 null 表示这是切换产生的新 run（跳过活跃 run 检查并打标记）
     */
    private RunView launchInternal(String taskId, String savepointPath, String trigger,
                                   String preflightNote, String switchoverId) {
        TaskRecord task = taskService.require(taskId);
        if (!engineClient.configured()) {
            throw ApiException.conflict(
                    "CDC 引擎未配置：请设置 dataark.engine.flink-cdc-home / flink-home / flink-rest-url 后再提交");
        }
        if (switchoverId == null) {
            runRepository.findActive(taskId).ifPresent(active -> {
                throw ApiException.conflict(
                        "任务已有活跃运行（run=" + active.id() + ", status=" + active.status()
                                + "）；请先停止或等待其结束");
            });
        }

        TaskSpecDocument document = taskService.currentDocument(taskId);
        assertNoFlinkSqlTargetClaim(taskId, task.currentVersion(), "task", taskId, document);
        // B07：有进行中的补数时，没有 sequence 保护就不允许同时跑实时同步
        guardAgainstActiveBackfill(task, document);
        // 只同步部分列时必须显式开启部分列更新，且目标表必须是 UNIQUE KEY：
        // 否则 Doris 会用默认值覆盖未同步列（静默丢数），见 ADR-0045
        guardPartialColumnWrites(document);
        // 准入策略取「生效值」（界面上可改），本次提交全程用同一份，避免中途变值导致判定不一致
        EngineSettings settings = engineSettings.current();
        int requiredSlots = document.parallelism();
        if (requiredSlots > settings.maxParallelism()) {
            throw ApiException.badRequest(
                    "并行度 " + requiredSlots + " 超过平台单任务上限 " + settings.maxParallelism()
                            + "（可在「引擎设置」页调整单任务并行度上限）");
        }

        // S1 方案 A（ADR-0062）：两种执行模式的准入完全不同——
        //   SHARED：看共享集群 slot/内存余量，不够可排队（历史行为）；
        //   DEDICATED：作业跑在自己的 JM+TM 上，共享集群 slot 与共享 JM Metaspace 都**不相关**，
        //              改看"专属集群套数/内存预算"，且**不排队**（独立资源没法靠等待变出来，
        //              排队只会让人误以为"等一会儿就能起"）。
        // 2026-12-12 实测：并行度 ≥ 2 时快照正常、增量断供（静默丢数据，平台仍显示运行中）。
        // 5 组单变量对照（1/2 表 × 1/2/3 并行度）证明与表数无关。根因修复前拒绝提交，
        // 宁可报错也不要让用户以为"在同步"。
        if (parallelismGuard != null && parallelismGuard.enabled()
                && requiredSlots > parallelismGuard.maxAllowed()) {
            throw ApiException.conflict("该任务的并行度是 " + requiredSlots + "，超过当前允许上限 "
                    + parallelismGuard.maxAllowed() + "（并行度直接决定 slot 占用）。"
                    + "已真机验证的范围是 1~" + ParallelismGuardProperties.VERIFIED_MAX_PARALLELISM
                    + "；需要更高吞吐请拆分任务，或由运维先验证后再调大 "                    + "dataark.engine.max-sync-parallelism");
        }

        boolean dedicatedMode = document.executionMode() != null && document.executionMode().dedicated();
        ClusterEndpoint dedicatedEndpoint = null;
        if (dedicatedMode) {
            if (!dedicatedClusters.enabled()) {
                throw ApiException.conflict("任务的执行模式是「专属集群」，但平台未开启专属集群"
                        + "（dataark.engine.dedicated.enabled=false）。请让管理员开启，"
                        + "或把任务改回共享模式（不改变作业逻辑）");
            }
        } else {
            // S1 安全网（**不是 S1 的修复**）：JM Metaspace 余量不足时拒绝新提交。
            // 为什么要在 slot 准入之前：这条限制与 slot 无关，且**排队也解决不了**——
            // 余量只会随提交次数减少，等下去不会变好。必须明确拒绝并说清下一步，
            // 而不是把作业丢给 Flink 等 JVM 抛 OOM（OOM 会连带杀掉正在正常运行的任务）。
            assertJmMetaspaceHeadroom();

            SlotAdmission admission = admissionFor(requiredSlots);
            if (!admission.admitted()) {
                if (settings.queueingEnabled()) {
                    return enqueue(task, trigger, savepointPath, requiredSlots, admission, switchoverId);
                }
                throw ApiException.conflict(admission.reason() + "；可等待资源释放后重试，或调大集群 slot");
            }
        }

        Instant now = Instant.now();
        String runId = "run_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        RunRecord run = new RunRecord(
                runId, taskId, task.currentVersion(), null, RunStatus.SUBMITTING, trigger,
                requiredSlots, null, blankToNull(savepointPath), null, null, now, null, null, now);
        // 部分唯一索引会在这里拦住并发提交（第二个插入直接失败）
        runRepository.insert(run, switchoverId);
        auditLogRepository.record(
                trigger.equals("RESUME") ? "TASK_RESUME" : "TASK_SUBMIT",
                "task", taskId, "version=" + task.currentVersion() + ",run=" + run.id()
                        + (dedicatedMode ? ",mode=DEDICATED" : ""));

        if (dedicatedMode) {
            // 先落 run 再起集群：集群实例要绑定 runId（"作业停了就回收"靠这个对应关系），
            // 而集群起不来时也要有一个 run 记录能写失败原因——否则用户只看到 409 不知道发生了什么。
            try {
                dedicatedEndpoint = dedicatedClusters.acquire(
                        taskId, task.currentVersion(), run.id(), requiredSlots);
            } catch (RuntimeException e) {
                String message = safeMessage(e);
                RunRecord failed = new RunRecord(
                        run.id(), run.taskId(), run.taskVersion(), null, RunStatus.FAILED,
                        run.trigger(), run.parallelism(), null, run.savepointPath(), null,
                        "专属集群准备失败：" + message,
                        run.createdAt(), null, Instant.now(), Instant.now());
                runRepository.update(failed);
                auditLogRepository.recordFailure("TASK_RUN_FAILED", "task_run", run.id(),
                        "专属集群准备失败：" + message);
                log.warn("专属集群准备失败 task={} run={}: {}", taskId, run.id(), message);
                // 容量/配置类拒绝必须**以 409 返给调用方**，不能只落一条 FAILED 运行记录：
                // 否则客户端看到 201（"提交成功"）却永远起不来，排队/重试逻辑也无从判断
                // （2026-12-12 并发准入验收就因此判失败：3 个提交全 201，实际只起了 2 套）。
                // 运行记录仍保留（审计需要），但状态码要如实。
                if (e instanceof ApiException api) {
                    throw api;
                }
                return toView(failed, task.name());
            }
        }

        return doSubmit(run, task, document, savepointPath, preflightNote, dedicatedEndpoint);
    }

    /** 容量不足时落一条排队记录（不提交、不占 Flink 资源）。 */
    /**
     * S1 安全网：JM Metaspace 余量检查（默认关闭，{@code dataark.engine.min-jm-metaspace-headroom-mb=0}）。
     *
     * <p>取不到指标时**不拦**：一次 REST 抖动不该停掉整条流水线；
     * 但要把"没评估"记进日志，避免事后以为评估过。
     */
    private void assertJmMetaspaceHeadroom() {
        long threshold = metaspaceGuard.minHeadroomMb();
        if (threshold <= 0) {
            return;
        }
        java.util.Optional<com.dataark.engine.flink.FlinkRestClient.MetaspaceUsage> usage =
                engineClient.jobManagerMetaspace();
        if (usage.isEmpty()) {
            log.info("JM Metaspace 指标取不到，本次提交跳过余量检查（threshold={} MiB）", threshold);
            return;
        }
        long headroomMb = usage.get().headroomBytes() / (1024 * 1024);
        if (headroomMb < threshold) {
            throw ApiException.conflict("JobManager Metaspace 余量不足：剩余 " + headroomMb
                    + " MiB，低于下限 " + threshold + " MiB（已用 "
                    + usage.get().usedBytes() / (1024 * 1024) + " MiB / 上限 "
                    + usage.get().maxBytes() / (1024 * 1024) + " MiB）。\n"
                    + "这是已知问题的安全网而不是修复：平台每提交一次作业，JobManager 会残留约 18MB "
                    + "用户代码类加载器且无法回收（见 docs/S1-METASPACE-ANALYSIS.md）。\n"
                    + "现在的拒绝是为了避免 JVM 在任意时刻 OOM —— 那会连带杀掉正在正常同步的任务。\n"
                    + "可选处置：① 重启 JobManager 回收（临时）；② 等待架构级方案（应用模式 / 升级 Flink / "
                    + "容量模型）落地；③ 如确认环境可承受，调低 dataark.engine.min-jm-metaspace-headroom-mb。");
        }
        log.info("JM Metaspace 余量 {} MiB ≥ 下限 {} MiB，允许提交", headroomMb, threshold);
    }

    private RunView enqueue(
            TaskRecord task, String trigger, String savepointPath, int requiredSlots,
            SlotAdmission admission, String switchoverId) {
        Instant now = Instant.now();
        RunRecord queued = new RunRecord(
                "run_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                task.id(), task.currentVersion(), null, RunStatus.QUEUED, trigger, requiredSlots,
                runRepository.nextQueueSeq(), blankToNull(savepointPath), null,
                "已排队：" + admission.reason(), now, null, null, now);
        runRepository.insert(queued, switchoverId);
        auditLogRepository.record(
                "TASK_QUEUE", "task", task.id(), "run=" + queued.id() + "," + admission.reason());
        log.info("任务已排队 task={} run={} reason={}", task.id(), queued.id(), admission.reason());
        return toView(queued, task.name());
    }

    /** 真正提交：写临时 YAML → CLI → 落 jobId；失败时若属容量问题则回队列而不是判死。 */
    /** 提交（无预检说明）。 */
    private RunView doSubmit(RunRecord run, TaskRecord task, TaskSpecDocument document,
                             String savepointPath) {
        return doSubmit(run, task, document, savepointPath, null, null);
    }

    /**
     * @param preflightNote B14：非 null 时附在提交消息里，说明「这次恢复没经过内容预检」
     */
    private RunView doSubmit(RunRecord run, TaskRecord task, TaskSpecDocument document,
                             String savepointPath, String preflightNote,
                             ClusterEndpoint dedicatedEndpoint) {
        Path pipelineFile = null;
        try {
            assertNoFlinkSqlTargetClaim(run.taskId(), run.taskVersion(), "task_run", run.id(),
                    document);
            // ETL 安全闸门（权威判定）：提交/恢复/切换/排队推进都必须过这里。
            // 保存期的检查只是早期反馈——两条并发保存各自看起来都没问题，
            // 只有在这里（真正占资源之前）再判一次，才能保证不安全的作业跑不起来。
            taskService.assertEtlSafeToLaunch(task.id());
            TaskSpec spec = assembleWithSecrets(task.name(), task.serverId(), document);
            String yaml = FlinkCdcYamlGenerator.generate(spec);
            // 提交期把「ETL 到底有没有生效」记一条：真机排障时最容易踩的坑就是
            // 任务配了计算列、作业也 RUNNING，但 YAML 里根本没有 transform，
            // 目标端算出来全是 NULL——没有这条日志只能去翻临时文件（提交后即删）。
            log.info("提交 pipeline：task={} version={} etlEnabled={} transforms={} routes={}",
                    task.name(), run.taskVersion(), document.etlEnabled(),
                    spec.transforms() == null ? 0 : spec.transforms().size(),
                    spec.routes() == null ? 0 : spec.routes().size());
            pipelineFile = writeSecureTempFile(yaml);
            // 专属集群：提交必须打到它自己的 REST/RPC（forCluster 会替换 -D 地址），
            // 否则作业会被丢到共享集群上，专属集群空转且"销毁后作业消失"无从解释。
            CdcEngineClient submitClient = dedicatedEndpoint == null
                    ? engineClient : engineClient.forCluster(dedicatedEndpoint);
            CdcEngineClient.SubmittedJob submitted = submitClient.submit(pipelineFile, savepointPath);
            RunRecord running = new RunRecord(
                    run.id(), run.taskId(), run.taskVersion(), submitted.jobId(), RunStatus.RUNNING,
                    run.trigger(), run.parallelism(), run.queueSeq(), run.savepointPath(), run.savepointTriggerId(),
                    "已提交：" + firstLine(submitted.outputTail())
                            + (preflightNote == null ? "" : "（保存点预检：" + preflightNote + "）"),
                    run.createdAt(), Instant.now(), null, Instant.now());
            runRepository.update(running);
            return toView(running, task.name());
        } catch (RuntimeException e) {
            String message = safeMessage(e);
            if (looksLikeCapacityProblem(message) && engineSettings.current().queueingEnabled()) {
                // 集群在「判断完容量」与「真正提交」之间被抢占：回队列，而不是让用户看到 FAILED
                RunRecord requeued = new RunRecord(
                        run.id(), run.taskId(), run.taskVersion(), null, RunStatus.QUEUED,
                        run.trigger(), run.parallelism(), run.queueSeq(), run.savepointPath(), run.savepointTriggerId(),
                        "已排队：提交时集群资源不足（" + message + "）",
                        run.createdAt(), null, null, Instant.now());
                runRepository.update(requeued);
                log.warn("提交遇资源不足，已回队列 run={}: {}", run.id(), message);
                return toView(requeued, task.name());
            }
            if (dedicatedEndpoint != null) {
                // 提交失败就回收集群：留着它既占内存，也会让下一次提交"复用"一个状态不明的集群
                dedicatedClusters.releaseByRun(run.id(), "提交失败，回收专属集群");
            }
            RunRecord failed = new RunRecord(
                    run.id(), run.taskId(), run.taskVersion(), run.jobId(), RunStatus.FAILED,
                    run.trigger(), run.parallelism(), run.queueSeq(), run.savepointPath(), run.savepointTriggerId(),
                    "提交失败：" + message,
                    run.createdAt(), null, Instant.now(), Instant.now());
            runRepository.update(failed);
            log.warn("提交任务失败 task={} run={}: {}", run.taskId(), run.id(), message);
            return toView(failed, task.name());
        } finally {
            deleteQuietly(pipelineFile);
        }
    }

    /**
     * 推进排队队列（先来先服务，不插队）。
     *
     * <p>语义：**队首拿不到容量就整体停住**，避免小作业不断插队导致大作业饿死。
     * 由 {@code RunQueueScheduler} 定时调用，也可由接口手动触发，便于排障与测试。
     *
     * @return 本次成功推进（真正提交）的 run 数
     */
    public int drainQueue() {
        if (!engineClient.configured()) {
            return 0;
        }
        int promoted = 0;
        int timeout = engineSettings.current().queueTimeout();
        for (RunRecord run : runRepository.findQueued()) {
            if (expireIfTimedOut(run, timeout)) {
                // 超时的直接出队并继续看下一条：它已经不占队列位置了
                continue;
            }
            SlotAdmission admission;
            try {
                admission = admissionFor(run.parallelism());
            } catch (RuntimeException e) {
                log.warn("排队推进时查询集群容量失败，本轮停止：{}", safeMessage(e));
                break;
            }
            if (!admission.admitted()) {
                // 队首都进不去，后面的不再尝试（FIFO 公平性）
                break;
            }
            TaskRecord task;
            try {
                task = taskService.require(run.taskId());
            } catch (RuntimeException e) {
                // 任务被删了：这条排队记录没有意义，标记失败
                RunRecord orphan = new RunRecord(
                        run.id(), run.taskId(), run.taskVersion(), null, RunStatus.FAILED, run.trigger(),
                        run.parallelism(), run.queueSeq(), run.savepointPath(), run.savepointTriggerId(), "任务已不存在，排队作废",
                        run.createdAt(), null, Instant.now(), Instant.now());
                runRepository.update(orphan);
                continue;
            }
            RunRecord submitting = new RunRecord(
                    run.id(), run.taskId(), run.taskVersion(), null, RunStatus.SUBMITTING, run.trigger(),
                    run.parallelism(), run.queueSeq(), run.savepointPath(), run.savepointTriggerId(), "已获得资源，提交中",
                    run.createdAt(), null, null, Instant.now());
            runRepository.update(submitting);
            TaskSpecDocument document = taskService.documentOfVersion(run.taskId(), run.taskVersion());
            doSubmit(submitting, task, document, run.savepointPath());
            promoted++;
            auditLogRepository.record("TASK_DEQUEUE", "task", run.taskId(), "run=" + run.id());
        }
        return promoted;
    }

    /** 手动重试：把排队的 run 立即尝试一次（容量仍不足则保持排队并返回原因）。 */
    public RunView retryQueued(String runId) {
        RunRecord run = requireRun(runId);
        if (run.status() != RunStatus.QUEUED) {
            throw ApiException.conflict("只有排队中的运行可以重试（当前 " + run.status() + "）");
        }
        SlotAdmission admission = admissionFor(run.parallelism());
        if (!admission.admitted()) {
            RunRecord stillQueued = new RunRecord(
                    run.id(), run.taskId(), run.taskVersion(), null, RunStatus.QUEUED, run.trigger(),
                    run.parallelism(), run.queueSeq(), run.savepointPath(), run.savepointTriggerId(), "仍在排队：" + admission.reason(),
                    run.createdAt(), null, null, Instant.now());
            runRepository.update(stillQueued);
            return toView(stillQueued, taskName(run.taskId()));
        }
        TaskRecord task = taskService.require(run.taskId());
        RunRecord submitting = new RunRecord(
                run.id(), run.taskId(), run.taskVersion(), null, RunStatus.SUBMITTING, run.trigger(),
                run.parallelism(), run.queueSeq(), run.savepointPath(), run.savepointTriggerId(), "已获得资源，提交中",
                run.createdAt(), null, null, Instant.now());
        runRepository.update(submitting);
        return doSubmit(submitting, task,
                taskService.documentOfVersion(run.taskId(), run.taskVersion()), run.savepointPath());
    }

    /**
     * 排队超时（B16）：等太久说明容量评估或调度出了问题，要让人知道。
     *
     * @return true 表示本条已因超时终结
     */
    private boolean expireIfTimedOut(RunRecord run, int timeoutSeconds) {
        if (timeoutSeconds <= 0) {
            return false;
        }
        Instant created = run.createdAt();
        if (created == null || created.plusSeconds(timeoutSeconds).isAfter(Instant.now())) {
            return false;
        }
        long waited = java.time.Duration.between(created, Instant.now()).toSeconds();
        String reason = "排队超时：已等待 " + waited + " 秒（上限 " + timeoutSeconds
                + " 秒），未获得可用资源；请检查集群容量或调大 dataark.engine.queue-timeout-seconds";
        RunRecord expired = run.copy(null, RunStatus.FAILED, null, null, reason,
                null, Instant.now(), Instant.now());
        runRepository.update(expired);
        auditLogRepository.recordFailure("TASK_QUEUE_TIMEOUT", "task_run", run.id(),
                "waitedSec=" + waited);
        log.warn("排队超时 run={} task={} 等待 {}s", run.id(), run.taskId(), waited);
        return true;
    }

    /** 集群容量与排队情况（界面展示 + 排障）。 */
    public CapacityView capacity() {
        int queued = runRepository.findQueued().size();
        EngineSettings settings = engineSettings.current();
        long minFree = settings.minFreeMemory();
        int budget = slotBudgetOrZero(settings);
        if (!engineClient.configured()) {
            return new CapacityView(false, 0, 0, budget, 0, queued,
                    "CDC 引擎未配置", 0, 0, 0, minFree, false);
        }
        ClusterOverview overview;
        try {
            overview = engineClient.clusterOverview();
        } catch (RuntimeException e) {
            return new CapacityView(true, 0, 0, budget, slotsInUse(), queued,
                    "集群查询失败：" + safeMessage(e), 0, 0, 0, minFree, false);
        }
        ClusterResources resources = safeResources();
        boolean known = resources != null && resources.known();
        // 内存取不到时 message 如实说明，不让界面把 0 当成"没有内存"
        String message = known ? "ok" : "ok（内存维度未评估：/taskmanagers 不可用或无 TM）";
        return new CapacityView(
                true, overview.slotsTotal(), overview.slotsAvailable(), budget,
                slotsInUse(), queued, message,
                known ? resources.cpuCores() : 0,
                known ? resources.physicalMb() : 0,
                known ? resources.freeMb() : 0,
                minFree, known);
    }

    /**
     * 平台已占用 slot 数 = 活跃 run 的并行度之和。
     *
     * <p>注意**不含 QUEUED**：排队的 run 还没占资源，否则会出现「排队把自己算成占用」的死锁。
     */
    int slotsInUse() {
        return runRepository.findActiveAll().stream()
                .filter(run -> run.status() != RunStatus.QUEUED)
                .mapToInt(RunRecord::parallelism)
                .sum();
    }

    /**
     * 部分列写入守卫（ADR-0045）。
     *
     * <p>判定链：路由带列映射 → 读源表结构判断是否"严格子集" → 是子集则必须
     * {@code partialColumnUpdate=true}，且目标表必须是 UNIQUE KEY（Doris 只支持
     * merge-on-write 唯一键表做部分列更新）。
     *
     * <p>为什么不在"保存任务"时就挡：保存是元数据操作，不该依赖两边数据库都可达；
     * 而提交本来就必须能连上库，在这里做远程校验代价可接受、且能挡住 API 直接调用。
     *
     * <p><b>读不到结构时降级为放行 + 告警</b>，而不是拒绝：元数据接口抖动不应该让
     * 所有正常任务都提交不了（那是把"信息不足"当成"配置错误"）。真正的防线是
     * 界面/契约层的全列默认 + 报告提示；这里只在能判断时严格拦截。
     */
    private void guardPartialColumnWrites(TaskSpecDocument document) {
        List<String> subsetTables = new ArrayList<>();
        List<String> sourceSchemas = new ArrayList<>();
        List<String> sinkSchemas = new ArrayList<>();

        DataSourceRecord source = datasourceRepository.findById(document.sourceDatasourceId()).orElse(null);
        DataSourceRecord sink = datasourceRepository.findById(document.sinkDatasourceId()).orElse(null);
        if (source == null || sink == null) {
            return; // 缺数据源由后续步骤给出明确错误
        }
        EncryptedSecret sourceSecret = datasourceRepository.findSecret(source.id())
                .orElseThrow(() -> ApiException.conflict("源数据源尚未保存密码：" + source.name()));
        EncryptedSecret sinkSecret = datasourceRepository.findSecret(sink.id())
                .orElseThrow(() -> ApiException.conflict("目标数据源尚未保存密码：" + sink.name()));
        String sourcePassword = secretCipher.decrypt(source.id(), sourceSecret);
        String sinkPassword = secretCipher.decrypt(sink.id(), sinkSecret);

        for (TableRouteSpec route : document.routes()) {
            if (route.columns().isEmpty()) {
                continue; // 全列直通，不存在部分列问题
            }
            // SQL 模式由 SQL 编译门面强制覆盖全部目标写入列（不开放 partial columns）；
            // 计算列可以替代源列，不能再用“源列数 > 映射列数”误判成部分列写入。
            if (route.etl() != null && route.etl().sqlMode()) {
                continue;
            }
            TableSchema sourceSchema;
            try {
                sourceSchema = metadataService.readTableFor(source, sourcePassword,
                        bareTableName(route.sourceTable()));
            } catch (RuntimeException e) {
                log.warn("无法读取源表结构，跳过部分列写入校验：{}（{}）",
                        route.sourceTable(), safeMessage(e));
                return;
            }
            Set<String> mapped = new HashSet<>();
            for (ColumnMapping mapping : route.columns()) {
                mapped.add(mapping.sourceColumn().toLowerCase(Locale.ROOT));
            }
            boolean strictSubset = sourceSchema != null
                    && sourceSchema.columns() != null
                    && !sourceSchema.columns().isEmpty()
                    && sourceSchema.columns().size() > mapped.size();
            if (strictSubset) {
                subsetTables.add(route.sourceTable());
                sourceSchemas.add(route.sourceTable() + "（源 " + sourceSchema.columns().size()
                        + " 列，映射 " + mapped.size() + " 列）");
            }
        }
        if (subsetTables.isEmpty()) {
            return;
        }
        if (!document.partialColumnUpdate()) {
            throw ApiException.conflict("该任务只同步部分列（" + String.join("、", sourceSchemas)
                    + "）。Doris 在未开启部分列更新时，会把未同步的列覆盖成默认值/NULL。"
                    + "请在任务里开启「允许部分列更新」（sink.properties.partial_columns=true）后再提交；"
                    + "若不想丢列，请改为全列同步");
        }
        for (TableRouteSpec route : document.routes()) {
            if (!subsetTables.contains(route.sourceTable())) {
                continue;
            }
            TableSchema sinkSchema;
            try {
                sinkSchema = metadataService.readTableFor(sink, sinkPassword, bareTableName(route.sinkTable()));
            } catch (RuntimeException e) {
                log.warn("无法读取目标表结构，跳过部分列更新模型校验：{}（{}）",
                        route.sinkTable(), safeMessage(e));
                return;
            }
            String model = sinkSchema == null || sinkSchema.keyModel() == null
                    ? null : sinkSchema.keyModel().type();
            if (model == null || !"UNIQUE".equalsIgnoreCase(model)) {
                sinkSchemas.add(route.sinkTable() + "（" + (model == null ? "未识别 Key 模型" : model) + "）");
            }
        }
        if (!sinkSchemas.isEmpty()) {
            throw ApiException.conflict("Doris 只支持 UNIQUE KEY（merge-on-write）表做部分列更新，"
                    + "以下目标表不满足：" + String.join("、", sinkSchemas)
                    + "。请改为全列同步，或改用 UNIQUE KEY 表");
        }
    }

    private static String bareTableName(String qualified) {
        int dot = qualified == null ? -1 : qualified.indexOf('.');
        return dot < 0 ? qualified : qualified.substring(dot + 1);
    }

    /**
     * B07：补数进行中时提交实时同步。
     *
     * <p>没有 sequence 保护就拒绝——两个写入源会按到达顺序互相覆盖（ADR-0013 实测）；
     * 配了 sequence 列则允许（Doris 按序列比较）。
     */
    private void guardAgainstActiveBackfill(TaskRecord task, TaskSpecDocument document) {
        BackfillJobRecord activeJob = backfillRepository.findActiveJob(task.id()).orElse(null);
        if (activeJob == null) {
            return;
        }
        if (WriteConcurrency.protectedBySequence(document)) {
            auditLogRepository.record("TASK_SUBMIT_CONCURRENT_BACKFILL", "task", task.id(),
                    "backfill=" + activeJob.id() + ",sequence=" + document.sequenceColumn());
            log.info("任务 {} 有进行中的补数 {}，但配置了 sequence 列，允许并发提交",
                    task.id(), activeJob.id());
            return;
        }
        throw ApiException.conflict(WriteConcurrency.blockedMessage(
                "有进行中的补数作业（" + activeJob.id() + "，status=" + activeJob.status() + "）"));
    }

    /**
     * 准入判定（B16：slot + 内存）。
     *
     * <p>内存信息取不到时**降级为只看 slot**，并在原因里注明——而不是
     * 假装内存充裕，也不是直接拒绝（后者会让 `/taskmanagers` 临时不可用变成全面停摆）。
     */
    private SlotAdmission admissionFor(int requiredSlots) {
        ClusterOverview overview = engineClient.clusterOverview();
        int used = slotsInUse();
        EngineSettings settings = engineSettings.current();
        int budget = settings.slotBudget() == null ? 0 : settings.slotBudget();
        int platformRemaining = budget <= 0 ? Integer.MAX_VALUE : Math.max(0, budget - used);
        ClusterResources resources = safeResources();
        long freeMemoryMb = resources != null && resources.known() ? resources.freeMb() : -1L;
        return SlotAdmission.evaluateWithMemory(requiredSlots, overview.slotsAvailable(),
                platformRemaining, freeMemoryMb, settings.minFreeMemory());
    }

    /** 取集群资源；失败返回 null（内存维度降级，不影响 slot 判定）。 */
    private ClusterResources safeResources() {
        try {
            return engineClient.clusterResources();
        } catch (RuntimeException e) {
            log.warn("查询集群内存资源失败，本次准入只看 slot：{}", safeMessage(e));
            return null;
        }
    }

    private int slotBudgetOrZero(EngineSettings settings) {
        return settings.slotBudget() == null ? 0 : settings.slotBudget();
    }

    /** 从提交输出里识别「集群资源不足」，用于回队列而不是判失败。 */
    static boolean looksLikeCapacityProblem(String message) {
        if (message == null) {
            return false;
        }
        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("noresourceavailable")
                || lower.contains("could not acquire the minimum required resources")
                || lower.contains("no enough slot")
                || lower.contains("insufficient resources");
    }

    // ------------------------------------------------------------------ 停止

    public RunView stop(String runId) {
        return terminate(runId, true);
    }

    public RunView cancel(String runId) {
        return terminate(runId, false);
    }

    private RunView terminate(String runId, boolean graceful) {
        RunRecord run = requireRun(runId);
        if (run.status() == RunStatus.QUEUED) {
            // 排队中的 run 没有 jobId，取消即直接结束（不涉及集群操作）
            RunRecord canceledQueued = new RunRecord(
                    run.id(), run.taskId(), run.taskVersion(), null, RunStatus.CANCELED, run.trigger(),
                    run.parallelism(), run.queueSeq(), run.savepointPath(), run.savepointTriggerId(), "已取消排队",
                    run.createdAt(), run.startedAt(), Instant.now(), Instant.now());
            runRepository.update(canceledQueued);
            auditLogRepository.record("TASK_CANCEL_QUEUED", "task_run", run.id(), "jobId=none");
            return toView(canceledQueued, taskName(run.taskId()));
        }
        if (!run.status().active()) {
            throw ApiException.conflict("运行已结束（status=" + run.status() + "），无需停止");
        }
        if (run.status() == RunStatus.STOPPING) {
            // 已在停止中：再点「停止」会重复触发保存点，直接拒绝；
            // 但「取消」是唯一的强制出口——保存点卡住/作业在崩溃重启时，
            // 用户必须能在平台内把作业停掉（现场 2026-12-03：只能去服务器 curl Flink）。
            if (graceful) {
                throw ApiException.conflict("运行正在停止中（run=" + run.id()
                        + "）；保存点还在生成或作业尚未收敛。可等待状态收敛，或直接「强制取消」（不生成保存点）");
            }
        }
        if (run.jobId() == null || run.jobId().isBlank()) {
            throw ApiException.conflict("该运行没有 jobId（提交尚未成功），无法停止");
        }
        // B14：优雅停止会把 Flink 实际写出的保存点路径带回来 —— 从 HDFS/S3 恢复就靠这个路径，
        // 靠人工去集群侧抄是不现实的（尤其路径里有随机后缀与时间戳）
        CdcEngineClient.StopResult stopResult = null;
        String savepointPath = run.savepointPath();
        String message;
        if (graceful) {
            stopResult = clientFor(run).stop(run.jobId());
            if (stopResult == null) {
                // 防御：实现方返回 null 时不能让停止接口 500（已发出的停止请求依然有效）
                message = "已请求优雅停止（未取回保存点信息）";
            } else {
                if (stopResult.savepointPath() != null && !stopResult.savepointPath().isBlank()) {
                    savepointPath = stopResult.savepointPath();
                }
                message = stopResult.describe();
            }
        } else {
            try {
                clientFor(run).cancel(run.jobId());
                message = run.status() == RunStatus.STOPPING
                        ? "已请求强制取消（不生成保存点），等待集群收敛"
                        : "已请求取消";
            } catch (RuntimeException e) {
                if (isJobGone(e)) {
                    // 作业早已不在 Flink（例如 JobManager 被重建）：直接收敛，
                    // 而不是把用户卡在 STOPPING 里等 10 分钟超时
                    RunRecord canceled = run.copy(null, RunStatus.CANCELED, null, null,
                            "作业在 Flink 中已不存在，已收敛为已取消",
                            run.startedAt(), Instant.now(), Instant.now());
                    runRepository.update(canceled);
                    auditLogRepository.record("TASK_CANCEL", "task_run", run.id(),
                            "jobId=" + run.jobId() + ",jobGone=true");
                    log.warn("取消时作业已不存在，直接收敛为 CANCELED run={} jobId={}",
                            run.id(), run.jobId());
                    return toView(canceled, taskName(run.taskId()));
                }
                throw e;
            }
        }
        // triggerId 必须落库：保存点可能还在写（pending），巡检凭它继续查路径（B18）
        String triggerId = stopResult == null ? null : blankToNull(stopResult.triggerId());
        RunRecord stopping = run.copy(null, RunStatus.STOPPING, blankToNull(savepointPath),
                triggerId, message, null, null, Instant.now());
        runRepository.update(stopping);
        if (graceful && stopping.savepointPath() != null) {
            // B03：登记到保存点清单，否则下一次运行覆盖字段后它就"消失"了
            savepointService.register(run.taskId(), run.id(), stopping.savepointPath(), triggerId);
        }
        auditLogRepository.record(
                graceful ? "TASK_STOP" : "TASK_CANCEL", "task_run", run.id(),
                "jobId=" + run.jobId()
                        + (stopResult == null ? "" : ",savepoint=" + stopResult.savepointPath()
                        + ",triggerId=" + stopResult.triggerId()));
        log.info("已请求停止 run={} jobId={} graceful={} savepoint={} pending={}",
                run.id(), run.jobId(), graceful, savepointPath,
                stopResult != null && stopResult.pending());
        return toView(stopping, taskName(run.taskId()));
    }

    // ------------------------------------------------------------------ 内部

    /** @param serverId 任务级权威 server-id（唯一索引保证不重复），优先于版本快照里的历史值 */
    private TaskSpec assembleWithSecrets(String taskName, String serverId, TaskSpecDocument document) {
        DataSourceRecord source = datasourceRepository.findById(document.sourceDatasourceId())
                .orElseThrow(() -> ApiException.conflict("源数据源不存在：" + document.sourceDatasourceId()));
        DataSourceRecord sink = datasourceRepository.findById(document.sinkDatasourceId())
                .orElseThrow(() -> ApiException.conflict("目标数据源不存在：" + document.sinkDatasourceId()));

        EncryptedSecret sourceSecret = datasourceRepository.findSecret(source.id())
                .orElseThrow(() -> ApiException.conflict("源数据源尚未保存密码：" + source.name()));
        EncryptedSecret sinkSecret = datasourceRepository.findSecret(sink.id())
                .orElseThrow(() -> ApiException.conflict("目标数据源尚未保存密码：" + sink.name()));

        String sourcePassword = secretCipher.decrypt(source.id(), sourceSecret);
        String sinkPassword = secretCipher.decrypt(sink.id(), sinkSecret);

        TaskSpec spec = pruneRedundantTransforms(
                assembler.assemble(
                        taskName, serverId, document, source, sink, sourcePassword, sinkPassword,
                        resolveSourceTimeZone(source, sourcePassword)),
                source, sourcePassword);
        try {
            TaskSpecValidator.validate(spec);
        } catch (TaskSpecException e) {
            throw ApiException.conflict("配置校验未通过：" + String.join("；", e.problems()));
        }
        return spec;
    }

    /**
     * 省略「全列直通」表的 projection。
     *
     * <p>为什么必须这么做：Flink CDC 3.7 把 {@code transform.projection} 交给 Calcite 校验，
     * 且 {@code TransformParser} 里 {@code SqlParser.Config.withCaseSensitive(true)}
     * （实测字节码 {@code iconst_1}）。于是**混合大小写列名**（如 {@code plan_finish_Time}）
     * 在源库不允许改名时必然失败：
     *
     * <pre>
     * CalciteContextException: Column 'plan_finish_Time' not found in any table
     * </pre>
     *
     * <p>而「选全部列 + 不改名」时 projection 本身就是冗余的：不写它，Flink CDC 直接透传
     * 源表 schema，不经过任何 SQL 解析。语义完全等价，且不影响部分列/改名场景（那些仍保留投影）。
     *
     * <p>读不到源表结构时**保持原样**（宁可维持旧行为，也不猜着删）。
     */
    private TaskSpec pruneRedundantTransforms(
            TaskSpec spec, DataSourceRecord source, String sourcePassword) {
        if (spec.transforms().isEmpty()) {
            return spec;
        }
        Map<String, List<String>> columnsByTable = new HashMap<>();
        List<TableTransform> kept = new ArrayList<>();
        for (TableTransform transform : spec.transforms()) {
            List<String> sourceColumns = columnsByTable.computeIfAbsent(transform.sourceTable(), table -> {
                try {
                    TableSchema schema = metadataService.readTableFor(
                            source, sourcePassword, bareTableName(table));
                    if (schema == null || schema.columns() == null) {
                        return List.of();
                    }
                    return schema.columns().stream().map(ColumnInfo::name).toList();
                } catch (RuntimeException e) {
                    log.warn("读取源表结构失败，保留 projection：{}（{}）", table, safeMessage(e));
                    return List.of();
                }
            });
            if (!sourceColumns.isEmpty()
                    && isPureIdentityProjection(transform)
                    && TableTransforms.isIdentityAndComplete(transform.columns(), sourceColumns)) {
                log.info("表 {} 为全列直通，省略 transform.projection（避免 Flink CDC 的大小写校验）",
                        transform.sourceTable());
            } else {
                kept.add(transform);
            }
        }
        return kept.size() == spec.transforms().size() ? spec : spec.withTransforms(kept);
    }

    /**
     * 只有「纯列直通」的 transform 才可以省略 projection。
     *
     * <p><b>2026-12-11 真机事故（必须保留判断）</b>：裁剪逻辑原来只看列映射，
     * 于是「全列 + 不改名 + 计算列」的任务被判成"冗余投影"整条删掉，计算列一起消失——
     * 作业照常 RUNNING、Doris 照常写入，只是那几列永远是 NULL。平台没有任何报错，
     * 只有逐列核对才能发现。
     *
     * <p>因此：**只要带计算列或过滤条件，这条 transform 就不是冗余的**，必须保留。
     */
    static boolean isPureIdentityProjection(TableTransform transform) {
        boolean hasComputed = transform.computedColumns() != null
                && !transform.computedColumns().isEmpty();
        boolean hasFilter = transform.filter() != null && !transform.filter().isBlank();
        return !hasComputed && !hasFilter;
    }

    /**
     * 解析源库服务器时区：显式配置优先，否则从源库探测。
     *
     * <p>为什么必须探测：Debezium 会用源库实际偏移校验 {@code server-time-zone}，不一致时
     * 作业启动即抛 {@code ValidationException} 并无限重启（现场 2026-12-03 事故）。
     * 探测失败（平台与源库网络不通、账号无权限等）时回退到配置值/UTC 并告警，
     * 不因此阻断提交——但会在作业侧暴露为 Flink 失败，所以日志必须留下线索。
     */
    private String resolveSourceTimeZone(DataSourceRecord source, String sourcePassword) {
        // 优先级：数据源上显式配置 > 平台级环境变量 > 探测 > UTC。
        // 数据源级最准：同一平台可能连多个时区的库，全局配置会张冠李戴。
        String configured = source.timeZone() != null && !source.timeZone().isBlank()
                ? source.timeZone().trim()
                : properties.sourceTimeZoneOrNull();
        if (configured != null) {
            return configured;
        }
        try {
            String detected = SourceTimeZones.detect(
                    source.host(), source.port(), source.database(), source.username(), sourcePassword);
            log.info("源库时区探测结果 source={} timeZone={}", source.id(), detected);
            return detected;
        } catch (RuntimeException e) {
            String fallback = properties.sourceTimeZoneOrDefault();
            log.warn("源库时区探测失败，回退 {}（若源库不是该时区，CDC 会在启动时报 timezone offset 不匹配）：source={} err={}",
                    fallback, source.id(), safeMessage(e));
            return fallback;
        }
    }

    /**
     * 把一条活跃 run 的状态与 Flink 对齐（B18）。
     *
     * <p>三件事，且顺序有意义：
     * <ol>
     *   <li><b>补保存点路径</b>：停止时若只拿到 triggerId（保存点还在写），
     *       这里凭它查 {@code operation.location} 把路径补上——否则 B14 的"稍后刷新可见"
     *       永远需要人工点；</li>
     *   <li><b>映射作业状态</b>：Flink 侧失败/取消/结束后，平台状态跟上；</li>
     *   <li><b>失败写审计</b>：作业自己失败（不是用户点取消）必须在审计里留痕——
     *       否则"谁的任务半夜挂了、挂了多久"没有记录可查。</li>
     * </ol>
     */
    /** 判断异常是否表示"Flink 侧已经没有这个作业"（HTTP 404），而不是临时不可达。 */
    private static boolean isJobGone(Throwable e) {
        Throwable cur = e;
        int guard = 0;
        while (cur != null && guard++ < 8) {
            if (cur instanceof com.dataark.engine.flink.EngineException ee && ee.statusCode() == 404) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    /**
     * STOPPING 卡死兜底：超过这个时长仍未收敛就判失败，避免永久阻塞该任务后续提交。
     *
     * <p>起点取「最后一次停止/取消请求的审计时间」（见 {@link
     * com.dataark.server.common.audit.AuditLogRepository#lastStopRequestedAt}）：
     * 用 startedAt 会误判长跑作业的正常停止，用 updatedAt 又会被每轮保存点解析刷新而永不超时。
     */
    private static final java.time.Duration STOPPING_TIMEOUT = java.time.Duration.ofMinutes(10);

    private RunRecord refreshState(RunRecord run) {
        if (run.status().terminal() || run.jobId() == null || run.jobId().isBlank()) {
            return run;
        }

        // STOPPING 超时兜底：任何原因（保存点卡住、作业已被 Flink 遗忘）导致长期不收敛时，
        // 判为 FAILED 释放该任务，避免后续 submit 永远 409。
        if (run.status() == RunStatus.STOPPING) {
            java.time.Instant stopAt = auditLogRepository.lastStopRequestedAt(run.id());
            if (stopAt != null && stopAt.isBefore(Instant.now().minus(STOPPING_TIMEOUT))) {
                String msg = "停止超时（" + STOPPING_TIMEOUT.toMinutes() + " 分钟未收敛），已判为失败。"
                        + "作业可能仍在 Flink 运行：请在运行面板点「强制取消」，"
                        + "或到 Flink UI 取消 jobId=" + run.jobId();
                RunRecord failed = run.copy(null, RunStatus.FAILED, null, null, msg,
                        run.startedAt(), Instant.now(), Instant.now());
                runRepository.update(failed);
                dedicatedClusters.releaseByRun(failed.id(), "停止超时后收敛为失败，回收专属集群");
                auditLogRepository.recordFailure("TASK_RUN_STOP_TIMEOUT", "task_run", run.id(), msg);
                log.warn("STOPPING 超时，收敛为 FAILED run={} jobId={} stopAt={}", run.id(), run.jobId(), stopAt);
                return failed;
            }
        }

        // 1) 保存点路径补全（可能让 STOPPING 收敛出路径，也可能发现保存点失败）
        RunRecord current = resolvePendingSavepoint(run);

        JobStatus status;
        try {
            status = clientFor(current).status(current.jobId());
        } catch (RuntimeException e) {
            // 作业在 Flink 侧已不存在（REST 返回 404）：这**不是**"查询失败可忽略"，
            // 而是真实现状——JobManager 被重建/容器重启后，内存态作业就没了。
            // 继续返回旧状态会让界面永远显示 RUNNING（虚报成功），所以必须收敛为终态。
            if (isJobGone(e)) {
                log.warn("作业在 Flink 中已不存在，判为 LOST run={} jobId={}", current.id(), current.jobId());
                RunRecord lost = current.copy(null, RunStatus.FAILED, null, null,
                        "作业在 Flink 中已不存在（JobManager 可能被重建，需重新提交）",
                        current.startedAt(), Instant.now(), Instant.now());
                runRepository.update(lost);
                // B69：先记「丢之前是什么状态」再记审计——恢复候选只认 from_status=RUNNING，
                // 这样"用户点了停止、作业随后消失"这类（STOPPING）不会被当成可恢复故障。
                lostRepository.mark(lost.id(), lost.taskId(), current.status().name(), Instant.now());
                // 作业没了 = 专属集群已无用途，必须回收（否则每次重启都会漏一套 JVM）
                dedicatedClusters.releaseByRun(lost.id(), "作业在 Flink 中已不存在，回收专属集群");
                auditLogRepository.recordFailure("TASK_RUN_LOST", "task_run", lost.id(),
                        "Flink 中找不到该 jobId（" + current.jobId() + "），已收敛为 FAILED，需重新提交");
                return lost;
            }
            log.warn("查询 Flink 状态失败 run={} jobId={}: {}",
                    current.id(), current.jobId(), safeMessage(e));
            return current;
        }
        RunStatus mapped = map(status.state(), current.status());
        boolean changed = mapped != current.status();
        if (!changed && current.endedAt() != null) {
            return current;
        }
        String message = describeClusterState(current, status, mapped);
        RunRecord updated = current.copy(null, mapped, null, null, message,
                current.startedAt() == null && mapped == RunStatus.RUNNING ? Instant.now() : current.startedAt(),
                mapped.terminal() ? Instant.now() : null, Instant.now())
                .withFlinkState(mapped.terminal() ? null : status.state());
        runRepository.update(updated);
        if (mapped.terminal()) {
            // 终态即回收：专属集群的定位是"跟着作业活"，作业结束还留着就是资源泄漏
            dedicatedClusters.releaseByRun(updated.id(), "运行结束（" + mapped + "），回收专属集群");
        }
        if (changed && mapped == RunStatus.FAILED) {
            // 只记「发生了状态变化」这一次，避免每轮巡检都重复写同一行审计
            auditLogRepository.recordFailure("TASK_RUN_FAILED", "task_run", updated.id(),
                    "jobId=" + updated.jobId() + ",flinkState=" + status.state()
                            + ",run=" + updated.id());
            log.warn("运行失败 run={} jobId={} flinkState={}",
                    updated.id(), updated.jobId(), status.state());
        }
        return updated;
    }

    /**
     * 凭 triggerId 把保存点路径补回来（B18 + B14）。
     *
     * <p>只在「有 triggerId 但还没有路径」时动作。三种结果：
     * 完成 → 落库路径；失败 → 把原因写进消息（不掩盖，也不据此把 run 判死——
     * 作业是否停了由 {@code /jobs/:id} 决定）；仍在进行 → 原样返回，下轮再查。
     */
    private RunRecord resolvePendingSavepoint(RunRecord run) {
        String triggerId = run.savepointTriggerId();
        boolean hasPath = run.savepointPath() != null && !run.savepointPath().isBlank();
        if (triggerId == null || triggerId.isBlank() || hasPath) {
            return run;
        }
        com.dataark.engine.flink.FlinkRestClient.SavepointOperation operation;
        try {
            operation = clientFor(run).savepointOperation(run.jobId(), triggerId);
        } catch (RuntimeException e) {
            log.warn("查询保存点状态失败 run={} triggerId={}: {}",
                    run.id(), triggerId, safeMessage(e));
            return run;
        }
        if (operation == null) {
            return run;
        }
        if (operation.completed() && operation.location() != null
                && !operation.location().isBlank()) {
            String message = "已停止，保存点：" + operation.location();
            RunRecord updated = run.copy(null, null, operation.location(), null, message,
                    null, null, Instant.now());
            runRepository.update(updated);
            savepointService.register(run.taskId(), run.id(), operation.location(), triggerId);
            auditLogRepository.record("TASK_SAVEPOINT_READY", "task_run", run.id(),
                    "jobId=" + run.jobId() + ",savepoint=" + operation.location());
            log.info("保存点路径已补全 run={} path={}", run.id(), operation.location());
            return updated;
        }
        if (operation.failed()) {
            // 保存点失败有两种：作业还在（可继续等 Flink 收敛）与作业已经没了（必须就地收敛）。
            // 后者若不收敛，run 会永久停在 STOPPING：既不能 cancel（"正在停止中"），
            // 也不能重新提交（"已有活跃运行"）——实测踩到的死锁。
            boolean jobGone = false;
            try {
                clientFor(run).status(run.jobId());
            } catch (RuntimeException e) {
                jobGone = isJobGone(e);
            }
            if (jobGone) {
                String gone = "停止时作业已不在 Flink（保存点无法获取），已收敛为 FAILED。"
                        + "原因：" + operation.failureCause();
                RunRecord failed = run.copy(null, RunStatus.FAILED, null, null, gone,
                        run.startedAt(), Instant.now(), Instant.now());
                runRepository.update(failed);
                // B69：这里是 STOPPING → 不恢复（用户本就想停），只把事实记下来便于排障时对准口径。
                lostRepository.mark(run.id(), run.taskId(), run.status().name(), Instant.now());
                auditLogRepository.recordFailure("TASK_RUN_LOST", "task_run", run.id(),
                        "jobId=" + run.jobId() + "，保存点失败且作业已不存在");
                log.warn("停止时作业已不存在，收敛为 FAILED run={} jobId={}", run.id(), run.jobId());
                return failed;
            }
            String message = "停止过程中保存点失败：" + operation.failureCause()
                    + "；可在运行面板点「强制取消」直接取消作业（不生成保存点）";
            RunRecord updated = run.copy(null, null, null, null, message, null, null, Instant.now());
            runRepository.update(updated);
            auditLogRepository.recordFailure("TASK_SAVEPOINT_FAILED", "task_run", run.id(),
                    "jobId=" + run.jobId() + ",triggerId=" + triggerId);
            return updated;
        }
        return run;
    }

    /**
     * Flink 状态 → 运行状态。
     *
     * <p>关键点：一旦我们发出停止/取消请求（{@code STOPPING}），**不能被 Flink 短暂的
     * RUNNING 覆盖**——否则停止意图丢失，最终 FINISHED 会被记成「自然结束」而不是「已停止」
     * （T006 端到端实测发现的缺陷）。因此：
     * <ul>
     *   <li>{@code STOPPING + RUNNING} → 仍为 {@code STOPPING}（等集群收敛）；</li>
     *   <li>{@code STOPPING + FINISHED} → {@code STOPPED}；</li>
     *   <li>未发过停止时的 {@code FINISHED} 才是 {@code FINISHED}。</li>
     * </ul>
     */
    static RunStatus map(String flinkState, RunStatus current) {
        if (flinkState == null) {
            return current;
        }
        return switch (flinkState.toUpperCase()) {
            case "FINISHED" -> current == RunStatus.STOPPING ? RunStatus.STOPPED : RunStatus.FINISHED;
            case "CANCELED" -> RunStatus.CANCELED;
            case "FAILED" -> RunStatus.FAILED;
            case "CANCELLING" -> RunStatus.STOPPING;
            case "CREATED", "INITIALIZING", "RESTARTING", "RUNNING", "RECONCILING" ->
                    current == RunStatus.STOPPING ? RunStatus.STOPPING : RunStatus.RUNNING;
            default -> current;
        };
    }

    /**
     * 集群侧状态 → 运维可读的一句话（含失败/重启的根因）。
     *
     * <p>现场 2026-12-03：作业因源库账号缺 {@code REPLICATION CLIENT} 无限重启，
     * 平台显示"运行中"，根因只在 JobManager 日志里。这里把 Flink 的异常首因写进运行记录，
     * 页面上就能直接看到"因为什么"。
     */
    private String describeClusterState(RunRecord current, JobStatus status, RunStatus mapped) {
        if (mapped == RunStatus.RUNNING && "RESTARTING".equalsIgnoreCase(status.state())) {
            String cause = rootCauseOrNull(current);
            return "集群侧重启中（Flink: RESTARTING）" + (cause == null ? "" : "：" + cause);
        }
        if (mapped == RunStatus.FAILED) {
            String cause = rootCauseOrNull(current);
            return "Flink 状态：" + status.state() + (cause == null ? "" : "：" + cause);
        }
        if (mapped == RunStatus.RUNNING && "RESTARTING".equalsIgnoreCase(current.flinkState())) {
            // 从重启回到正常运行：给一次明确的"已恢复"，避免页面停在上一条重启消息上
            return "作业已恢复运行（Flink: RUNNING）";
        }
        return current.message();
    }

    /** 取 Flink 异常根因；拿不到返回 null（不影响状态机）。 */
    private String rootCauseOrNull(RunRecord current) {
        try {
            java.util.Optional<String> cause = clientFor(current).jobRootCause(current.jobId());
            return cause == null ? null : cause.orElse(null);
        } catch (RuntimeException e) {
            log.debug("读取作业异常失败 run={}: {}", current.id(), safeMessage(e));
            return null;
        }
    }

    private RunRecord requireRun(String runId) {        return runRepository.findById(runId)
                .orElseThrow(() -> ApiException.notFound("运行记录不存在: " + runId));
    }

    private String taskName(String taskId) {
        return taskService.require(taskId).name();
    }

    private RunView toView(RunRecord run, String taskName) {
        return new RunView(
                run.id(), run.taskId(), taskName, run.taskVersion(), run.jobId(), run.status(), run.trigger(),
                run.parallelism(), run.queueSeq(), run.savepointPath(), run.savepointTriggerId(), run.message(), run.createdAt(), run.startedAt(),
                run.endedAt(), run.updatedAt(), run.flinkState());
    }

    /** 写权限 600 的临时 YAML（POSIX 系统生效；Windows 上退化为默认权限并记录）。 */
    private Path writeSecureTempFile(String yaml) {
        Path file = null;
        try {
            file = Files.createTempFile("dataark-pipeline-", ".yaml");
            try {
                Files.setPosixFilePermissions(file, Set.of(
                        PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
            } catch (UnsupportedOperationException | IOException ignored) {
                log.debug("当前平台不支持 POSIX 权限，临时 YAML 使用默认权限");
            }
            Files.writeString(file, yaml, StandardCharsets.UTF_8);
            return file;
        } catch (IOException e) {
            deleteQuietly(file);
            throw new IllegalStateException("无法写入临时 pipeline 文件", e);
        }
    }

    private void deleteQuietly(Path file) {
        if (file == null) {
            return;
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            log.warn("临时 pipeline 文件删除失败: {}", file.getFileName());
        }
    }

    private static String safeMessage(RuntimeException e) {
        String message = e.getMessage();
        if (message == null || message.isBlank()) {
            return e.getClass().getSimpleName();
        }
        return message.length() > 500 ? message.substring(0, 500) : message;
    }

    private static String firstLine(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String[] lines = text.split("\\R");
        return lines.length == 0 ? "" : lines[lines.length - 1];
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
