package com.dataark.server.backfill;

import com.dataark.server.backfill.dto.BackfillJobView;
import com.dataark.server.backfill.dto.CreateBackfillFromReconcileRequest;
import com.dataark.server.backfill.dto.BackfillShardView;
import com.dataark.server.backfill.dto.CreateBackfillRequest;
import com.dataark.server.backfill.load.DorisStreamLoadClient;
import com.dataark.server.backfill.load.LoadResult;
import com.dataark.server.backfill.source.BackfillSourceReader;
import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.audit.AuditLogRepository;
import com.dataark.server.datasource.DataSourceRecord;
import com.dataark.server.datasource.DataSourceRepository;
import com.dataark.server.datasource.MysqlJdbcUrls;
import com.dataark.server.security.EncryptedSecret;
import com.dataark.server.security.SecretCipher;
import com.dataark.server.task.TaskRecord;
import com.dataark.server.task.TaskService;
import com.dataark.server.reconcile.ReconcileDiffRecord;
import com.dataark.server.reconcile.ReconcileJobRecord;
import com.dataark.server.reconcile.ReconcileKind;
import com.dataark.server.reconcile.ReconcileRepository;
import com.dataark.server.reconcile.ReconcileStatus;
import com.dataark.server.recovery.RecoveryRepository;
import com.dataark.server.task.WriteConcurrency;
import com.dataark.server.task.run.RunRecord;
import com.dataark.server.task.run.RunRepository;
import com.dataark.server.task.spec.TableRouteSpec;
import com.dataark.server.task.spec.TaskSpecDocument;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

/**
 * 历史补数编排（T007）。
 *
 * <p>流程：创建（规划分片并落库）→ 启动（异步按分片执行）→ 每片「只读查询 + Stream Load」→
 * 汇总状态；失败分片可重试，已成功的分片在重跑时跳过（断点续跑）。
 *
 * <p>安全与正确性：
 * <ul>
 *   <li>源端**只读**，SQL 由平台生成（白名单标识符 + 字面量），不接受外部片段；</li>
 *   <li>密码只在执行时解密，不落库、不进日志；</li>
 *   <li>同一分片的所有重试复用同一 Stream Load label —— Doris 按 label 去重，
 *       因此「重试」不会产生重复行；</li>
 *   <li>同一任务同时只允许一个未结束的补数作业（服务检查 + 部分唯一索引）。</li>
 * </ul>
 */
@Service
public class BackfillService {

    private static final Logger log = LoggerFactory.getLogger(BackfillService.class);
    private static final int DEFAULT_SHARDS = 4;
    private static final int DEFAULT_BATCH_SIZE = 2000;
    private static final int DEFAULT_MAX_ATTEMPTS = 3;
    /** 读取核对差异样本的上限（与核对的 sampleLimit 上限一致）。 */
    private static final int MAX_DIFF_SAMPLES = 1000;
    private static final int LOAD_TIMEOUT_SECONDS = 300;

    /**
     * 分片执行中的进度落库节流（B65）。
     *
     * <p>原先只在**分片结束时**写一次 rows_loaded，于是执行期间分片一直是 PENDING、rows_loaded=0。
     * 真实故障现场（2026-11-26 的 B34 压测）就是这样：Doris 里已经写进 275,001 行，
     * 而接口仍报 {@code rowsLoaded=0, succeededShards=0}——运维无法区分"在推进"和"卡死"。
     *
     * <p>两条触发条件取先到者：按时间（每 2 秒）或按批数（每 10 批）。
     * 单靠时间会让很慢的分片长时间无进度，单靠批数在超大表上又可能很久才写一次。
     */
    private static final long PROGRESS_MIN_INTERVAL_MS = 2_000;
    private static final int PROGRESS_MAX_BATCHES = 10;

    private final BackfillRepository repository;
    private final TaskService taskService;
    private final DataSourceRepository datasourceRepository;
    private final SecretCipher secretCipher;
    private final BackfillSourceReader sourceReader;
    private final DorisStreamLoadClient loadClient;
    private final Executor executor;
    private final AuditLogRepository auditLogRepository;
    private final RunRepository runRepository;
    private final ObjectMapper objectMapper;
    private final ReconcileRepository reconcileRepository;
    /** B69 决策 5：恢复会话的「待恢复」窗口也要挡住补数。 */
    private final RecoveryRepository recoveryRepository;
    private final EtlBackfillRenderer etlBackfillRenderer;

    @org.springframework.beans.factory.annotation.Autowired
    public BackfillService(
            BackfillRepository repository,
            TaskService taskService,
            DataSourceRepository datasourceRepository,
            SecretCipher secretCipher,
            BackfillSourceReader sourceReader,
            DorisStreamLoadClient loadClient,
            @Qualifier("backfillRunnableExecutor") Executor executor,
            AuditLogRepository auditLogRepository,
            RunRepository runRepository,
            ObjectMapper objectMapper,
            ReconcileRepository reconcileRepository,
            RecoveryRepository recoveryRepository,
            EtlBackfillRenderer etlBackfillRenderer) {
        this.repository = repository;
        this.taskService = taskService;
        this.datasourceRepository = datasourceRepository;
        this.secretCipher = secretCipher;
        this.sourceReader = sourceReader;
        this.loadClient = loadClient;
        this.executor = executor;
        this.auditLogRepository = auditLogRepository;
        this.runRepository = runRepository;
        this.objectMapper = objectMapper;
        this.reconcileRepository = reconcileRepository;
        this.recoveryRepository = recoveryRepository;
        this.etlBackfillRenderer = etlBackfillRenderer;
    }

    /**
     * 兼容构造器：不含 ETL 渲染器（旧测试用）。
     *
     * <p>ETL 任务走到补数时会显式报错，而不是静默按非 ETL 处理——静默降级会让补数悄悄少算计算列。
     */
    public BackfillService(
            BackfillRepository repository, TaskService taskService,
            DataSourceRepository datasourceRepository, SecretCipher secretCipher,
            BackfillSourceReader sourceReader, DorisStreamLoadClient loadClient,
            @Qualifier("backfillRunnableExecutor") Executor executor,
            AuditLogRepository auditLogRepository, RunRepository runRepository,
            ObjectMapper objectMapper, ReconcileRepository reconcileRepository,
            RecoveryRepository recoveryRepository) {
        this(repository, taskService, datasourceRepository, secretCipher, sourceReader, loadClient,
                executor, auditLogRepository, runRepository, objectMapper, reconcileRepository,
                recoveryRepository, null);
    }

    // ------------------------------------------------------------------ 创建

    public BackfillJobView create(String taskId, CreateBackfillRequest request) {
        TaskRecord task = taskService.require(taskId);
        TaskSpecDocument document = taskService.currentDocument(taskId);

        // 排队模型：同一任务允许多条 PLANNED（按创建时间排队），但同时只允许一条 RUNNING。
        // 以前这里直接 409，导致多张表只能「跑完一张再建下一张」。
        String queuedBehind = repository.findRunningJob(taskId).map(BackfillJobRecord::id).orElse(null);

        String tableName = requireText(request.tableName(), "表名");
        TableRouteSpec route = document.routes().stream()
                .filter(item -> item.sourceTable().endsWith("." + tableName))
                .findFirst()
                .orElseThrow(() -> ApiException.badRequest(
                        "表 " + tableName + " 不在任务配置的同步表里：" + document.sourceTables()));

        // 排队只针对不同表：同一张表重复建会把同一段数据灌两遍（DUPLICATE KEY 直接翻倍）
        repository.findActiveJobForTable(taskId, tableName).ifPresent(active -> {
            throw ApiException.conflict("该表已有未结束的补数作业（" + active.id() + "，status="
                    + active.status() + "）；等它结束或先取消，再建新的");
        });

        // P3 护栏：ETL 任务的三类禁止场景（部分输出字段 / partial_columns / 共享目标表 / filter+实时并发）。
        //
        // **必须排在 guardAgainstRealtimeWrite 之前**：那条通用提示是"配 sequence 列就能并发"，
        // 而 filter 任务即使配了 sequence 也不允许并发（行跨出过滤条件会删除目标行）。
        // 顺序反了会把用户引到一条走不通的路上（2026-12-11 真机验收发现）。
        List<String> requestColumns = request.columns() == null ? List.of()
                : request.columns().stream().map(CreateBackfillRequest.ColumnRequest::sourceColumn).toList();
        EtlBackfillGuard.checkCreate(document, route, requestColumns,
                runRepository.findActive(taskId).isPresent(),
                document.etlEnabled() ? taskService.etlFilterConflicts(document, taskId) : List.of());

        // B07：实时同步在跑时，没有 sequence 保护就不允许并发补数
        guardAgainstRealtimeWrite(task, document);

        BackfillMode mode = parseMode(request.mode());        int shardCount = request.shardCount() == null ? DEFAULT_SHARDS : request.shardCount();
        int batchSize = request.batchSize() == null ? DEFAULT_BATCH_SIZE : request.batchSize();
        int maxAttempts = request.maxAttempts() == null ? DEFAULT_MAX_ATTEMPTS : request.maxAttempts();

        if (batchSize < 100 || batchSize > 100_000) {
            throw ApiException.badRequest("batchSize 必须在 100-100000 之间");
        }
        if (maxAttempts < 1 || maxAttempts > 10) {
            throw ApiException.badRequest("maxAttempts 必须在 1-10 之间");
        }

        List<BackfillShardPlan> plans;
        try {
            plans = BackfillPlanner.plan(mode, request.rangeColumn(),
                    request.rangeStart(), request.rangeEnd(), shardCount);
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest(e.getMessage());
        }

        Instant now = Instant.now();
        String jobId = "bf_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        BackfillJobRecord job = new BackfillJobRecord(
                jobId, task.id(), task.currentVersion(), tableName, route.sinkTable(), mode,
                request.rangeColumn().trim(), request.rangeStart().trim(), request.rangeEnd().trim(), null,
                queuedBehind == null ? null : "已排队：前面还有补数作业在跑（" + queuedBehind + "），结束后自动开始",
                plans.size(), batchSize, maxAttempts, BackfillStatus.PLANNED, false,
                plans.size(), 0, 0, 0L, null, now, null, null, now);
        repository.insertJob(job);

        // ETL 绑定：**创建时固化**（表达式文本、版本、规则版本、快照指纹）。
        // 之后执行/续跑只读这份快照，运行中改配置不影响在跑的作业。
        BackfillEtlBinding binding = renderBinding(job, document, route);
        if (binding != null) {
            repository.insertEtl(binding);
        }

        List<BackfillShardRecord> shards = plans.stream()
                .map(plan -> new BackfillShardRecord(
                        "bs_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                        jobId, plan.index(), plan.predicate(), ShardStatus.PENDING, 0, 0, 0, null,
                        null, null, now))
                .toList();
        repository.insertShards(shards);

        auditLogRepository.record("BACKFILL_CREATE", "backfill", jobId,
                "task=" + taskId + ",table=" + tableName + ",mode=" + mode + ",shards=" + plans.size());
        return toView(job, task.name());
    }

    // ------------------------------------------------------------------ 执行

    /**
     * 按核对的差异键发起补数（B20 补数联动）。
     *
     * <p>刻意保留的三条诚实边界（都写进返回的 message，也都有测试）：
     * <ol>
     *   <li><b>EXTRA 键补不了</b>：多余键是「目标端有、源端没有」，补数只会复制源端数据，删不掉它们；</li>
     *   <li><b>抽样覆盖不完整</b>：核对只保存 sampleLimit 条样本，若差异总数大于样本数，
     *       本次补数只覆盖已知样本，剩余差异要再次核对；</li>
     *   <li><b>只支持单列整数主键</b>：键值一律解析为 long 再生成字面量，
     *       从而保持「用户字符串永不进入 predicate」的注入防护。</li>
     * </ol>
     */
    public BackfillJobView createFromReconcile(String taskId, CreateBackfillFromReconcileRequest request) {
        TaskRecord task = taskService.require(taskId);
        TaskSpecDocument document = taskService.currentDocument(taskId);

        ReconcileJobRecord reconcile = reconcileRepository.findById(request.reconcileJobId())
                .orElseThrow(() -> ApiException.notFound("核对作业不存在: " + request.reconcileJobId()));
        if (!taskId.equals(reconcile.taskId())) {
            throw ApiException.badRequest("该核对不属于当前任务，不能跨任务补数");
        }
        if (reconcile.status() != ReconcileStatus.DIFF_FOUND) {
            throw ApiException.conflict("该核对没有发现差异（status=" + reconcile.status()
                    + "），无需补数");
        }
        if (reconcile.truncated()) {
            // 截断时差异只覆盖「已扫描的键前缀」，据此补数会给出不完整的修复，必须拒绝
            throw ApiException.conflict("该核对未完整（已达扫描上限 truncated=true），差异键不完整；"
                    + "请先用更大的 maxKeys 或更小范围重跑核对");
        }

        List<String> keyColumns = splitCsv(reconcile.keyColumns());
        if (keyColumns.size() != 1) {
            throw ApiException.badRequest("按差异键补数只支持单列主键（该核对使用组合键 "
                    + reconcile.keyColumns() + "），请改用区间补数");
        }
        String keyColumn = keyColumns.get(0);

        Set<ReconcileKind> kinds = parseKinds(request.kinds());
        List<ReconcileDiffRecord> diffs = reconcileRepository.findDiffs(
                reconcile.id(), null, MAX_DIFF_SAMPLES);

        long fieldTotal = reconcile.fieldDiffs();
        Set<String> keys = new LinkedHashSet<>();
        int extraSamples = 0;
        for (ReconcileDiffRecord diff : diffs) {
            if (diff.kind() == ReconcileKind.EXTRA) {
                extraSamples++;
                continue;
            }
            if (!kinds.contains(diff.kind())) {
                continue;
            }
            keys.add(keyValueOf(diff.keyValue()));
        }
        // 字段差异一条记录只对应一个键，但同一键可能有多列差异 —— 用集合去重后再和计数比较
        long knownDiffKeys = reconcile.missingKeys() + fieldTotal;
        if (keys.isEmpty()) {
            if (extraSamples > 0 && kinds.size() == 1 && kinds.contains(ReconcileKind.EXTRA)) {
                throw ApiException.badRequest("EXTRA（多余键）无法通过补数修复：补数只复制源端数据，"
                        + "不会删除目标端多出来的行");
            }
            throw ApiException.conflict("该核对的差异里没有可补数的键"
                    + (extraSamples > 0 ? "（只有多余键，补数无法修复）" : ""));
        }

        repository.findActiveJob(taskId).ifPresent(active -> {
            throw ApiException.conflict(
                    "该任务已有未结束的补数作业（" + active.id() + "，status=" + active.status() + "）");
        });
        guardAgainstRealtimeWrite(task, document);

        List<BackfillShardPlan> plans;
        try {
            plans = BackfillPlanner.planKeys(keyColumn, List.copyOf(keys));
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest(e.getMessage());
        }

        int batchSize = request.batchSize() == null ? DEFAULT_BATCH_SIZE : request.batchSize();
        if (batchSize < 100 || batchSize > 100_000) {
            throw ApiException.badRequest("batchSize 必须在 100-100000 之间");
        }
        String tableName = bareTableName(reconcile.tableName(), document);

        Instant now = Instant.now();
        String jobId = "bf_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String joinedKeys = String.join(",", keys);
        BackfillJobRecord job = new BackfillJobRecord(
                jobId, task.id(), task.currentVersion(), tableName, reconcile.sinkTable(),
                BackfillMode.KEYS, keyColumn, null, null, joinedKeys,
                linkedNotes(null, keys.size(), knownDiffKeys, extraSamples, reconcile),
                plans.size(), batchSize, DEFAULT_MAX_ATTEMPTS, BackfillStatus.PLANNED, false,
                plans.size(), 0, 0, 0L, null, now, null, null, now);
        repository.insertJob(job);
        repository.insertShards(plans.stream()
                .map(plan -> new BackfillShardRecord(
                        "shard_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                        jobId, plan.index(), plan.predicate(), ShardStatus.PENDING, 0, 0, 0,
                        null, null, null, now))
                .toList());

        auditLogRepository.record("BACKFILL_FROM_RECONCILE", "task", taskId,
                "reconcile=" + reconcile.id() + ",keys=" + keys.size() + ",shards=" + plans.size());

        // 说明走 notes（执行期不会被覆盖），message 交给执行状态
        return start(jobId);
    }

    /** 把联动时用户必须知道的三件事拼到 message 上（不隐藏）。 */
    private String linkedNotes(String base, int keyCount, long knownDiffKeys, int extraSamples,
                               ReconcileJobRecord reconcile) {
        StringBuilder notes = new StringBuilder(base == null ? "" : base);
        notes.append("；已按核对差异发起补数：覆盖 ").append(keyCount).append(" 个键");
        if (knownDiffKeys > keyCount) {
            notes.append("（核对只保存了 ").append(reconcile.sampleLimit())
                    .append(" 条样本，另有约 ").append(knownDiffKeys - keyCount)
                    .append(" 个差异键未覆盖，补数后请再次核对）");
        }
        if (extraSamples > 0 || reconcile.extraKeys() > 0) {
            notes.append("；多余键 ").append(Math.max(extraSamples, reconcile.extraKeys()))
                    .append(" 个无法通过补数修复（补数不删除目标端多出的行）");
        }
        return notes.toString();
    }

    private String bareTableName(String tableName, TaskSpecDocument document) {
        for (TableRouteSpec route : document.routes()) {
            if (route.sourceTable().endsWith("." + tableName) || route.sourceTable().equals(tableName)) {
                return tableName.contains(".") ? tableName.substring(tableName.lastIndexOf('.') + 1) : tableName;
            }
        }
        throw ApiException.badRequest("表 " + tableName + " 已不在任务配置里");
    }

    /** {@code 1=123} → {@code 123}（单列主键时只有一段）。 */
    private static String keyValueOf(String keyValue) {
        if (keyValue == null || keyValue.isBlank()) {
            throw ApiException.badRequest("核对差异记录缺少键值，无法补数");
        }
        int index = keyValue.indexOf('=');
        String value = index < 0 ? keyValue : keyValue.substring(index + 1);
        if ("<null>".equals(value)) {
            throw ApiException.badRequest("差异键为 NULL，无法按主键补数");
        }
        return value;
    }

    private static Set<ReconcileKind> parseKinds(List<String> kinds) {
        if (kinds == null || kinds.isEmpty()) {
            return EnumSet.of(ReconcileKind.MISSING, ReconcileKind.FIELD);
        }
        Set<ReconcileKind> parsed = EnumSet.noneOf(ReconcileKind.class);
        for (String kind : kinds) {
            try {
                parsed.add(ReconcileKind.valueOf(kind.trim().toUpperCase(Locale.ROOT)));
            } catch (IllegalArgumentException e) {
                throw ApiException.badRequest("kinds 只允许 MISSING / FIELD / EXTRA");
            }
        }
        return parsed;
    }

    private static List<String> splitCsv(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        return List.of(value.split(","));
    }

    public BackfillJobView start(String jobId) {
        BackfillJobRecord job = requireJob(jobId);
        // B07：创建到启动之间实时同步可能被拉起来，执行前再校验一次
        TaskSpecDocument launchDocument = taskService.documentOfVersion(job.taskId(), job.taskVersion());
        guardAgainstRealtimeWrite(taskService.require(job.taskId()), launchDocument);
        // P3：ETL 约束在启动/重试入口同样生效（不能只在创建时校验）
        launchDocument.routes().stream()
                .filter(item -> item.sourceTable().endsWith("." + job.tableName()))
                .findFirst()
                .ifPresent(route -> EtlBackfillGuard.checkLaunch(launchDocument, route,
                        runRepository.findActive(job.taskId()).isPresent(),
                        launchDocument.etlEnabled()
                                ? taskService.etlFilterConflicts(launchDocument, job.taskId())
                                : List.of()));
        if (job.status() == BackfillStatus.RUNNING) {
            throw ApiException.conflict("补数作业正在运行中：" + jobId);
        }
        // 同一任务同时只允许一条 RUNNING：后来的排队，等前一个结束后由调度器拉起
        repository.findRunningJob(job.taskId()).ifPresent(running -> {
            if (!running.id().equals(job.id())) {
                throw ApiException.conflict("该任务已有补数作业在执行（" + running.id()
                        + "），本作业已排队，将在其结束后自动开始");
            }
        });
        if (job.status() == BackfillStatus.SUCCEEDED) {
            throw ApiException.conflict("补数作业已全部成功，无需重跑：" + jobId);
        }
        if (job.status() == BackfillStatus.PLANNED || job.status() == BackfillStatus.PARTIAL
                || job.status() == BackfillStatus.FAILED) {
            Instant now = Instant.now();
            BackfillJobRecord running = new BackfillJobRecord(
                    job.id(), job.taskId(), job.taskVersion(), job.tableName(), job.sinkTable(), job.mode(),
                    job.rangeColumn(), job.rangeStart(), job.rangeEnd(), job.keys(), job.notes(),
                    job.shardCount(), job.batchSize(),
                    job.maxAttempts(), BackfillStatus.RUNNING, false, job.totalShards(),
                    job.succeededShards(), 0, job.rowsLoaded(), "执行中", now,
                    job.startedAt() == null ? now : job.startedAt(), null, now);
            repository.updateJob(running);
            executor.execute(() -> executeQuietly(running.id()));
            // 同步执行器（测试）会在这里就把作业跑完，因此必须回读最新状态，
            // 否则返回的是执行前的 RUNNING 快照（真实缺陷，被集成测试抓到）
            BackfillJobRecord latest = requireJob(jobId);
            return toView(latest, taskName(latest.taskId()));
        }
        throw ApiException.conflict("当前状态不可启动：" + job.status());
    }

    /**
     * 推进补数队列：每个任务拉起自己最早的 PLANNED 作业（该任务当前没有 RUNNING 时）。
     *
     * <p>为什么放在调度器里而不是执行线程里：作业可能以各种方式结束
     * （成功/失败/取消/进程重启后残留 RUNNING），统一由巡检收敛最可靠。
     *
     * @return 本次真正启动的作业数
     */
    public int drainQueue() {
        int started = 0;
        for (String jobId : repository.findNextQueuedJobIds(20)) {
            try {
                start(jobId);
                started++;
            } catch (RuntimeException e) {
                // 实时同步在跑且没有 sequence 保护等情况：保持排队，下一轮再试，不要刷成错误
                log.debug("补数排队推进跳过 job={}：{}", jobId, e.getMessage());
            }
        }
        return started;
    }

    public BackfillJobView cancel(String jobId) {
        BackfillJobRecord job = requireJob(jobId);
        if (job.status().terminal()) {
            throw ApiException.conflict("补数作业已结束（" + job.status() + "），无需取消");
        }
        repository.requestCancel(jobId);
        repository.skipPendingShards(jobId);
        BackfillJobRecord canceled = new BackfillJobRecord(
                job.id(), job.taskId(), job.taskVersion(), job.tableName(), job.sinkTable(), job.mode(),
                job.rangeColumn(), job.rangeStart(), job.rangeEnd(), job.keys(), job.notes(),
                job.shardCount(), job.batchSize(),
                job.maxAttempts(), BackfillStatus.CANCELED, true, job.totalShards(),
                job.succeededShards(), job.failedShards(), job.rowsLoaded(),
                "已取消（已完成的分片保留，未执行分片标记 SKIPPED）",
                job.createdAt(), job.startedAt(), Instant.now(), Instant.now());
        repository.updateJob(canceled);
        auditLogRepository.record("BACKFILL_CANCEL", "backfill", jobId, "status=CANCELED");
        return toView(canceled, taskName(job.taskId()));
    }

    /** 只重试失败分片：成功分片保持不动（断点续跑）。 */
    public BackfillJobView retryFailed(String jobId) {
        BackfillJobRecord job = requireJob(jobId);
        if (job.status() == BackfillStatus.RUNNING) {
            throw ApiException.conflict("补数作业正在运行中，不能重试：" + jobId);
        }
        int reset = repository.resetFailedShards(jobId);
        if (reset == 0) {
            throw ApiException.conflict("没有失败分片可重试：" + jobId);
        }
        auditLogRepository.record("BACKFILL_RETRY", "backfill", jobId, "resetShards=" + reset);
        return start(jobId);
    }

    /** 执行主循环：按分片推进，分片之间检查取消标记。 */
    void execute(String jobId) {
        BackfillJobRecord job = requireJob(jobId);
        List<BackfillShardRecord> shards = repository.findShards(jobId);
        String sourcePassword = decryptSourcePassword(job);

        int succeeded = 0;
        int failed = 0;
        long rowsLoaded = 0;

        for (BackfillShardRecord shard : shards) {
            BackfillJobRecord latest = requireJob(jobId);
            if (latest.cancelRequested()) {
                break;
            }
            if (shard.status() == ShardStatus.SUCCEEDED || shard.status() == ShardStatus.SKIPPED) {
                succeeded += shard.status() == ShardStatus.SUCCEEDED ? 1 : 0;
                rowsLoaded += shard.rowsLoaded();
                continue;
            }
            // 快照本轮开始前的累计值：进度回调需要「截至本分片之前」的作业级计数
            final int succeededBefore = succeeded;
            final int failedBefore = failed;
            final long rowsBefore = rowsLoaded;
            BackfillShardRecord result = executeShard(job, shard, sourcePassword,
                    new ShardProgress() {
                        @Override
                        public void report(BackfillShardRecord runningShard, long shardRowsLoaded) {
                            repository.updateShard(runningShard);
                            // 必须用 updateProgress：updateJob 会把 cancel_requested 写回旧值，
                            // 每 2 秒一次足以把用户点的「取消」冲掉
                            repository.updateProgress(job.id(), succeededBefore, failedBefore,
                                    rowsBefore + shardRowsLoaded,
                                    "执行中：分片 " + runningShard.shardIndex() + " 已加载 "
                                            + shardRowsLoaded + " 行");
                        }
                    });
            if (result.status() == ShardStatus.SUCCEEDED) {
                succeeded++;
            } else {
                failed++;
            }
            rowsLoaded += result.rowsLoaded();

            // 每片结束都落一次进度，便于界面看到推进过程；同样不碰 cancel_requested
            repository.updateProgress(job.id(), succeeded, failed, rowsLoaded, "执行中");
        }

        BackfillJobRecord finalJob = requireJob(jobId);
        int skipped = (int) repository.findShards(jobId).stream()
                .filter(item -> item.status() == ShardStatus.SKIPPED).count();
        List<BackfillShardRecord> all = repository.findShards(jobId);
        int totalSucceeded = (int) all.stream().filter(s -> s.status() == ShardStatus.SUCCEEDED).count();
        int totalFailed = (int) all.stream().filter(s -> s.status() == ShardStatus.FAILED).count();
        long totalRows = all.stream().mapToLong(BackfillShardRecord::rowsLoaded).sum();

        BackfillStatus status;
        String message;
        if (finalJob.cancelRequested()) {
            status = BackfillStatus.CANCELED;
            message = "已取消：成功 " + totalSucceeded + " 片，跳过 " + skipped + " 片";
        } else if (totalFailed == 0) {
            status = BackfillStatus.SUCCEEDED;
            message = "全部成功：" + totalSucceeded + " 片";
        } else if (totalSucceeded == 0) {
            status = BackfillStatus.FAILED;
            message = "全部失败：" + totalFailed + " 片";
        } else {
            status = BackfillStatus.PARTIAL;
            message = "部分成功：成功 " + totalSucceeded + " 片，失败 " + totalFailed + " 片";
        }

        BackfillJobRecord finished = new BackfillJobRecord(
                finalJob.id(), finalJob.taskId(), finalJob.taskVersion(), finalJob.tableName(),
                finalJob.sinkTable(), finalJob.mode(), finalJob.rangeColumn(), finalJob.rangeStart(),
                finalJob.rangeEnd(), finalJob.keys(), finalJob.notes(), finalJob.shardCount(),
                finalJob.batchSize(),
                finalJob.maxAttempts(),
                status, finalJob.cancelRequested(), finalJob.totalShards(), totalSucceeded, totalFailed,
                totalRows, message, finalJob.createdAt(), finalJob.startedAt(), Instant.now(), Instant.now());
        repository.updateJob(finished);
        auditLogRepository.record("BACKFILL_FINISH", "backfill", jobId,
                "status=" + status + ",succeeded=" + totalSucceeded + ",failed=" + totalFailed
                        + ",rows=" + totalRows);
    }

    /**
     * 执行单个分片。
     *
     * @param onProgress 执行中的进度回调：进入分片、以及每 N 批/每 2 秒各报一次。
     *                   <b>不能省</b>——否则分片在跑完前对外一直显示 PENDING/0 行（见 B65）。
     */
    private BackfillShardRecord executeShard(BackfillJobRecord job, BackfillShardRecord shard,
                                             String password, ShardProgress onProgress) {
        Instant startedAt = Instant.now();
        RuntimeException lastError = null;
        for (int attempt = shard.attempts() + 1; attempt <= job.maxAttempts(); attempt++) {
            long[] loaded = {0L};
            long[] readRows = {0L};
            // for 循环变量不能直接被 lambda 捕获（编译期即报错），先取一份 final 副本
            final int currentAttempt = attempt;
            try {
                DataSourceRecord source = sourceDataSource(job);
                List<BackfillSourceReader.ColumnPair> columns = columnsOf(job);
                BackfillEtlBinding binding = repository.findEtl(job.id()).orElse(null);
                List<BackfillSourceReader.ComputedColumn> computed = computedColumnsOf(binding);
                List<String> fenodes = List.of(fenodeOf(job));
                // 进入分片就先落一次 RUNNING：让"正在执行"这件事在库里有痕迹，
                // 而不是跑完才第一次出现（否则慢分片与卡死无法区分）
                onProgress.report(runningShard(shard, currentAttempt, 0, 0, startedAt), 0L);
                // 批次序号：**每次尝试都从 1 重新编号**。
                // - 每批必须独立 label，否则第 2 批起会被 Doris 当作 "Label Already Exists" 丢弃
                //   （真实 E2E 抓到：每片只加载了第一个批次，5000 行只进了 4000 行）；
                // - 重新编号 + 读取按分片列排序 ⇒ 重试时第 n 批仍是同一批数据 ⇒ label 去重等价幂等。
                int[] batchIndex = {0};
                int[] batchesSinceReport = {0};
                long[] lastReportAt = {System.currentTimeMillis()};
                long read = sourceReader.read(
                        new BackfillSourceReader.ShardReadRequest(
                                jdbcUrlOf(source), source.username(), password, source.database(),
                                job.tableName(), shard.predicate(), job.rangeColumn(), columns,
                                computed, binding == null ? null : binding.filterSql(),
                                job.batchSize()),
                        batch -> {
                            if (batch.isEmpty()) {
                                return;
                            }
                            String label = "dataark_bf_" + job.id() + "_" + shard.shardIndex()
                                    + "_" + batchIndex[0]++;
                            LoadResult result = loadClient.load(new DorisStreamLoadClient.LoadRequest(
                                    fenodes, sinkDatabase(job), sinkTableName(job), sinkUsername(job),
                                    sinkPassword(job), label, toJson(batch), LOAD_TIMEOUT_SECONDS,
                                    // 目标表声明了 sequence 列时，Stream Load 必须带上该属性，
                                    // 否则 Doris 拒绝整批（真机 2026-12-11）。取**绑定版本**的配置，
                                    // 不读当前配置——续跑不能用改过的规则。
                                    boundDocument(job).sequenceColumn()));
                            if (!result.success()) {
                                throw new IllegalStateException("Stream Load 未成功：" + result.rawStatus());
                            }
                            loaded[0] += result.loadedRows();
                            readRows[0] += batch.size();
                            batchesSinceReport[0]++;
                            long now = System.currentTimeMillis();
                            if (batchesSinceReport[0] >= PROGRESS_MAX_BATCHES
                                    || now - lastReportAt[0] >= PROGRESS_MIN_INTERVAL_MS) {
                                batchesSinceReport[0] = 0;
                                lastReportAt[0] = now;
                                onProgress.report(runningShard(shard, currentAttempt, readRows[0],
                                        loaded[0], startedAt), loaded[0]);
                            }
                        });
                long rowsRead = read;
                long rowsLoaded = loaded[0];
                BackfillShardRecord succeeded = new BackfillShardRecord(
                        shard.id(), shard.jobId(), shard.shardIndex(), shard.predicate(),
                        ShardStatus.SUCCEEDED, attempt, rowsRead, rowsLoaded, null,
                        startedAt, Instant.now(), Instant.now());
                repository.updateShard(succeeded);
                return succeeded;
            } catch (RuntimeException e) {
                lastError = e;
                log.warn("分片失败 job={} shard={} attempt={}/{}: {}",
                        job.id(), shard.shardIndex(), attempt, job.maxAttempts(), e.getMessage());
            }
        }

        BackfillShardRecord failed = new BackfillShardRecord(
                shard.id(), shard.jobId(), shard.shardIndex(), shard.predicate(), ShardStatus.FAILED,
                job.maxAttempts(), 0, 0, truncate(lastError == null ? "未知错误" : lastError.getMessage()),
                startedAt, Instant.now(), Instant.now());
        repository.updateShard(failed);
        return failed;
    }

    /** 构造「执行中」的分片记录（RUNNING、无结束时间）。 */
    private static BackfillShardRecord runningShard(BackfillShardRecord shard, int attempt,
                                                    long rowsRead, long rowsLoaded, Instant startedAt) {
        return new BackfillShardRecord(
                shard.id(), shard.jobId(), shard.shardIndex(), shard.predicate(), ShardStatus.RUNNING,
                attempt, rowsRead, rowsLoaded, null, startedAt, null, Instant.now());
    }

    /** 分片执行中的进度回调。 */
    @FunctionalInterface
    private interface ShardProgress {
        void report(BackfillShardRecord runningShard, long shardRowsLoaded);
    }

    private void executeQuietly(String jobId) {
        try {
            execute(jobId);
        } catch (RuntimeException e) {
            log.error("补数作业执行异常 job={}", jobId, e);
            BackfillJobRecord job = requireJob(jobId);
            repository.updateJob(new BackfillJobRecord(
                    job.id(), job.taskId(), job.taskVersion(), job.tableName(), job.sinkTable(), job.mode(),
                    job.rangeColumn(), job.rangeStart(), job.rangeEnd(), job.keys(), job.notes(),
                    job.shardCount(), job.batchSize(),
                    job.maxAttempts(), BackfillStatus.FAILED, job.cancelRequested(), job.totalShards(),
                    job.succeededShards(), job.failedShards(), job.rowsLoaded(),
                    "执行异常：" + truncate(e.getMessage()), job.createdAt(), job.startedAt(),
                    Instant.now(), Instant.now()));
        }
    }

    // ------------------------------------------------------------------ 查询

    public List<BackfillJobView> list(String taskId) {
        TaskRecord task = taskService.require(taskId);
        return repository.findJobsByTask(taskId).stream().map(job -> toView(job, task.name())).toList();
    }

    public BackfillJobView get(String jobId) {
        BackfillJobRecord job = requireJob(jobId);
        return toView(job, taskName(job.taskId()));
    }

    public List<BackfillShardView> shards(String jobId) {
        requireJob(jobId);
        return repository.findShards(jobId).stream()
                .map(shard -> new BackfillShardView(
                        shard.shardIndex(), shard.predicate(), shard.status(), shard.attempts(),
                        shard.rowsRead(), shard.rowsLoaded(), shard.lastError(),
                        shard.startedAt(), shard.endedAt()))
                .toList();
    }

    /**
     * B07：补数与实时同步并发写同一张表。
     *
     * <p>没有 sequence 保护时按到达顺序互相覆盖（ADR-0013 实测），因此直接拒绝；
     * 配了 sequence 列则允许并发（Doris 按序列比较，收敛到较新版本），并记一条审计。
     */
    private void guardAgainstRealtimeWrite(TaskRecord task, TaskSpecDocument document) {
        // B69 决策 5：任务正在「等待恢复」时不允许建补数。
        // 这段窗口是既有守卫的盲区——作业已被判 LOST（没有活跃 run），恢复还没提交，
        // 此时建补数会与随后的"全量重扫"同时写同一张 Doris 表。
        // 一旦恢复真的提交出去（哪怕只是 QUEUED），下面的活跃 run 判断就接管了。
        if (recoveryRepository.hasPendingRecovery(task.id())) {
            throw ApiException.conflict(
                    "该任务正在等待作业恢复（ADR-0057）：恢复会重新提交实时同步，"
                            + "此时建补数可能与全量重扫同时写同一张表；请先在「作业恢复」里处理完，或取消该恢复会话");
        }
        RunRecord activeRun = runRepository.findActive(task.id()).orElse(null);
        if (activeRun == null) {
            return;
        }
        if (WriteConcurrency.protectedBySequence(document)) {
            auditLogRepository.record("BACKFILL_CONCURRENT_WITH_RUN", "backfill", task.id(),
                    "run=" + activeRun.id() + ",sequence=" + document.sequenceColumn());
            log.info("任务 {} 已有实时同步 run={}，但配置了 sequence 列（{}），允许并发补数",
                    task.id(), activeRun.id(), document.sequenceColumn());
            return;
        }
        throw ApiException.conflict(
                WriteConcurrency.blockedMessage(
                        "正在实时同步（run=" + activeRun.id() + "，status=" + activeRun.status() + "）"));
    }

    // ------------------------------------------------------------------ 内部

    private BackfillJobRecord requireJob(String jobId) {
        return repository.findJob(jobId)
                .orElseThrow(() -> ApiException.notFound("补数作业不存在: " + jobId));
    }

    private String taskName(String taskId) {
        return taskService.require(taskId).name();
    }

    private DataSourceRecord sourceDataSource(BackfillJobRecord job) {
        TaskSpecDocument document = taskService.currentDocument(job.taskId());
        return datasourceRepository.findById(document.sourceDatasourceId())
                .orElseThrow(() -> ApiException.conflict("源数据源不存在：" + document.sourceDatasourceId()));
    }

    private DataSourceRecord sinkDataSource(BackfillJobRecord job) {
        TaskSpecDocument document = taskService.currentDocument(job.taskId());
        return datasourceRepository.findById(document.sinkDatasourceId())
                .orElseThrow(() -> ApiException.conflict("目标数据源不存在：" + document.sinkDatasourceId()));
    }

    private String decryptSourcePassword(BackfillJobRecord job) {
        DataSourceRecord source = sourceDataSource(job);
        EncryptedSecret secret = datasourceRepository.findSecret(source.id())
                .orElseThrow(() -> ApiException.conflict("源数据源尚未保存密码：" + source.name()));
        return secretCipher.decrypt(source.id(), secret);
    }

    /**
     * 列映射：**从绑定版本读**，不是当前版本。
     *
     * <p>原实现用 {@code currentDocument} 会导致"续跑时配置已被改过"的作业按新配置读取，
     * 与已写入的分片不一致（P3 修正）。版本不存在时退回当前版本只是为了兼容历史作业。
     */
    private List<BackfillSourceReader.ColumnPair> columnsOf(BackfillJobRecord job) {
        TaskSpecDocument document = boundDocument(job);
        return document.routes().stream()
                .filter(route -> route.sourceTable().endsWith("." + job.tableName()))
                .findFirst()
                .map(route -> route.columns().stream()
                        .map(column -> new BackfillSourceReader.ColumnPair(
                                column.sourceColumn(), column.sinkColumn()))
                        .toList())
                .orElse(List.of());
    }

    /**
     * **绑定版本**的任务快照（P3 的核心不变量）。
     *
     * <p>补数与续跑一律读作业创建时固化的 {@code taskVersion}，禁止读当前版本——
     * 否则"中途改了配置再续跑"会用新规则写旧分片，前半段与后半段数据来自两套规则。
     * 版本不存在时退回当前版本只为兼容历史作业（迁移前创建的补数没有版本号）。
     */
    private TaskSpecDocument boundDocument(BackfillJobRecord job) {
        try {
            return taskService.documentOfVersion(job.taskId(), job.taskVersion());
        } catch (RuntimeException e) {
            return taskService.currentDocument(job.taskId());
        }
    }

    /** 从固化绑定里取出计算列（执行期不重新渲染表达式）。 */
    private static List<BackfillSourceReader.ComputedColumn> computedColumnsOf(BackfillEtlBinding binding) {
        if (binding == null) {
            return List.of();
        }
        return EtlBackfillRenderer.parseProjection(binding.projectionJson()).stream()
                .map(entry -> new BackfillSourceReader.ComputedColumn(entry.getKey(), entry.getValue()))
                .toList();
    }

    /** 渲染并固化绑定；非 ETL 表返回 {@code null}（走原有补数路径）。 */
    private BackfillEtlBinding renderBinding(BackfillJobRecord job, TaskSpecDocument document,
                                             TableRouteSpec route) {
        if (!document.etlEnabled() || !route.hasEtl()) {
            return null;
        }
        if (etlBackfillRenderer == null) {
            throw ApiException.badRequest(
                    "该任务启用了数据转换（ETL），但补数服务未装配表达式渲染器，拒绝按非 ETL 方式补数");
        }
        try {
            return etlBackfillRenderer.render(job.id(), job.taskVersion(), document.etlRulesVersion(),
                    taskService.require(job.taskId()).sourceDatasourceId(), route, document.toString());
        } catch (IllegalStateException e) {
            throw ApiException.badRequest("补数无法使用该 ETL 配置：" + e.getMessage());
        }
    }

    private String jdbcUrlOf(DataSourceRecord source) {
        // 统一 URL 构造：时区策略（按 MySQL 会话时区解释 TIMESTAMP）是数据正确性的一部分，
        // 不能在补数侧单独硬编码 serverTimezone=UTC（曾导致写入值整体 +8 小时）
        return MysqlJdbcUrls.build(source.host(), source.port(), source.database());
    }

    private String fenodeOf(BackfillJobRecord job) {
        DataSourceRecord sink = sinkDataSource(job);
        int httpPort = sink.httpPort() == null ? 8030 : sink.httpPort();
        return sink.host() + ":" + httpPort;
    }

    private String sinkDatabase(BackfillJobRecord job) {
        String sinkTable = job.sinkTable();
        int dot = sinkTable.indexOf('.');
        return dot > 0 ? sinkTable.substring(0, dot) : sinkTable;
    }

    private String sinkTableName(BackfillJobRecord job) {
        String sinkTable = job.sinkTable();
        int dot = sinkTable.indexOf('.');
        return dot > 0 ? sinkTable.substring(dot + 1) : sinkTable;
    }

    private String sinkUsername(BackfillJobRecord job) {
        return sinkDataSource(job).username();
    }

    private String sinkPassword(BackfillJobRecord job) {
        DataSourceRecord sink = sinkDataSource(job);
        EncryptedSecret secret = datasourceRepository.findSecret(sink.id())
                .orElseThrow(() -> ApiException.conflict("目标数据源尚未保存密码：" + sink.name()));
        return secretCipher.decrypt(sink.id(), secret);
    }

    private String toJson(List<java.util.Map<String, Object>> rows) {
        try {
            return objectMapper.writeValueAsString(rows);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("批次序列化失败", e);
        }
    }

    private BackfillJobView toView(BackfillJobRecord job, String taskName) {
        return new BackfillJobView(
                job.id(), job.taskId(), taskName, job.taskVersion(), job.tableName(), job.sinkTable(),
                job.mode().name(), job.rangeColumn(), job.rangeStart(), job.rangeEnd(), job.notes(),
                job.shardCount(), job.batchSize(), job.maxAttempts(), job.status(), job.cancelRequested(), job.totalShards(),
                job.succeededShards(), job.failedShards(), job.rowsLoaded(), job.message(),
                job.createdAt(), job.startedAt(), job.endedAt(), job.updatedAt());
    }

    private static BackfillMode parseMode(String mode) {
        try {
            return BackfillMode.valueOf(requireText(mode, "分片模式").toUpperCase());
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("分片模式只支持 TIME / KEY / KEYS");
        }
    }

    private static String requireText(String value, String label) {
        if (value == null || value.isBlank()) {
            throw ApiException.badRequest(label + "不能为空");
        }
        return value.trim();
    }

    private static String truncate(String value) {
        if (value == null) {
            return "未知错误";
        }
        return value.length() <= 300 ? value : value.substring(0, 300);
    }

}
