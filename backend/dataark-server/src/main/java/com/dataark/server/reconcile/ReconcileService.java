package com.dataark.server.reconcile;

import com.dataark.server.backfill.BackfillMode;
import com.dataark.server.backfill.BackfillPlanner;
import com.dataark.server.backfill.BackfillShardPlan;
import com.dataark.server.common.api.ApiException;
import com.dataark.server.metadata.MetadataService;
import com.dataark.server.metadata.TableSchema;
import com.dataark.server.common.audit.AuditLogRepository;
import com.dataark.server.datasource.DataSourceRecord;
import com.dataark.server.datasource.DataSourceRepository;
import com.dataark.server.security.EncryptedSecret;
import com.dataark.server.reconcile.dto.CreateReconcileRequest;
import com.dataark.server.reconcile.dto.ReconcileDiffView;
import com.dataark.server.reconcile.dto.ReconcileJobView;
import com.dataark.server.security.SecretCipher;
import com.dataark.server.task.TaskRecord;
import com.dataark.server.task.TaskService;
import com.dataark.server.task.WriteConcurrency;
import com.dataark.server.task.spec.ColumnMapping;
import com.dataark.server.task.spec.ComputedColumnSpec;
import com.dataark.server.task.spec.TableRouteSpec;
import com.dataark.server.task.spec.TaskSpecDocument;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

/**
 * 数据核对（T008）。
 *
 * <p>设计原则（PRD）：**数量一致 ≠ 内容一致**，因此四类结果分开统计：
 * <ol>
 *   <li>{@code sourceRows}/{@code sinkRows}：两侧行数（可限定月/日范围）；</li>
 *   <li>{@code missingKeys}：源端有、目标端没有的键；</li>
 *   <li>{@code extraKeys}：目标端有、源端没有的键；</li>
 *   <li>{@code fieldDiffs}：两侧同键但字段值不同的键数。</li>
 * </ol>
 *
 * <p>实现方式：两侧各扫一次，把「键文本 → 行哈希」装进内存做集合比对。
 * 不用 merge-join/ORDER BY，是因为 SQL 排序规则（collation）与 Java 字符串比较可能不一致，
 * 反而会制造假差异；哈希比对只依赖相等性，语义更稳。
 *
 * <p>诚实性约束：
 * <ul>
 *   <li>扫描带上限（{@code maxKeys}），超出即 {@code truncated=true}，结论文案明确写「未完整核对」；</li>
 *   <li>差异样本有上限（{@code sampleLimit}），但计数是完整的（在被扫描范围内）；</li>
 *   <li>任务未配置 sequence 列时，报告追加提示：可能受乱序/并发写入影响（B05/B07）。</li>
 * </ul>
 */
@Service
public class ReconcileService {

    private static final Logger log = LoggerFactory.getLogger(ReconcileService.class);
    private static final int DEFAULT_MAX_KEYS = 50_000;
    private static final int DEFAULT_SAMPLE_LIMIT = 100;
    private static final int MAX_MAX_KEYS = 500_000;
    /** 分片数上限：与补数一致，避免一次规划出上百条片把库和源端压垮。 */
    private static final int MAX_SHARDS = 64;
    private static final int DEFAULT_SHARDS = 1;
    private static final int MAX_SAMPLE_LIMIT = 1000;

    private final ReconcileRepository repository;
    private final ReconcileShardRepository shardRepository;
    private final MetadataService metadataService;
    private final TaskService taskService;
    private final DataSourceRepository datasourceRepository;
    private final SecretCipher secretCipher;
    private final ReconcileRowSource sourceReader;
    private final ReconcileRowSource sinkReader;
    private final Executor executor;
    private final AuditLogRepository auditLogRepository;
    /** 计算列表达式渲染（与补数同一套规则：P4 要求两边不各写一份）。 */
    private final com.dataark.server.backfill.EtlBackfillRenderer etlRenderer;
    /** settle 判定要读运行状态（R-6：写入期间核对的差异可能是延迟）。 */
    private final com.dataark.server.task.run.RunRepository runRepository;
    private final ReconcileProperties reconcileProperties;

    public ReconcileService(
            ReconcileRepository repository,
            ReconcileShardRepository shardRepository,
            MetadataService metadataService,
            TaskService taskService,
            DataSourceRepository datasourceRepository,
            SecretCipher secretCipher,
            @Qualifier("reconcileSourceReader") ReconcileRowSource sourceReader,
            @Qualifier("reconcileSinkReader") ReconcileRowSource sinkReader,
            @Qualifier("reconcileExecutor") Executor executor,
            AuditLogRepository auditLogRepository,
            com.dataark.server.backfill.EtlBackfillRenderer etlRenderer,
            com.dataark.server.task.run.RunRepository runRepository,
            ReconcileProperties reconcileProperties) {
        this.repository = repository;
        this.shardRepository = shardRepository;
        this.metadataService = metadataService;
        this.taskService = taskService;
        this.datasourceRepository = datasourceRepository;
        this.secretCipher = secretCipher;
        this.sourceReader = sourceReader;
        this.sinkReader = sinkReader;
        this.executor = executor;
        this.auditLogRepository = auditLogRepository;
        this.etlRenderer = etlRenderer;
        this.runRepository = runRepository;
        this.reconcileProperties = reconcileProperties;
    }

    // ------------------------------------------------------------------ 创建与启动

    public ReconcileJobView create(String taskId, CreateReconcileRequest request) {
        TaskRecord task = taskService.require(taskId);
        TaskSpecDocument document = taskService.currentDocument(taskId);

        String tableName = requireText(request.tableName(), "表名");
        TableRouteSpec route = document.routes().stream()
                .filter(item -> item.sourceTable().endsWith("." + tableName))
                .findFirst()
                .orElseThrow(() -> ApiException.badRequest(
                        "表 " + tableName + " 不在任务配置的同步表里"));

        List<String> mappedSinkColumns = columnMappingsOf(document, route).stream()
                .map(ColumnMapping::sinkColumn)
                .toList();
        // P4：计算列也能被核对——它的期望值由**源库按同一份 AST 快照**算出来。
        // 没有这一步，ETL 任务最该被核对的那几列反而永远核不到（2026-12-11 确认的能力缺口）。
        boolean etlTask = document.etlEnabled() && route.hasEtl();
        List<String> computedSinkColumns = etlTask
                ? route.etl().computedColumns().stream().map(ComputedColumnSpec::sinkColumn).toList()
                : List.of();
        List<String> comparableColumns = new java.util.ArrayList<>(mappedSinkColumns);
        for (String computed : computedSinkColumns) {
            if (!comparableColumns.contains(computed)) {
                comparableColumns.add(computed);
            }
        }
        List<String> keyColumns = normalizeColumns(request.keyColumns(), "组合键列");
        for (String column : keyColumns) {
            if (!mappedSinkColumns.contains(column)) {
                throw ApiException.badRequest("组合键列 " + column + " 不在该表的字段映射里");
            }
            if (computedSinkColumns.contains(column)) {
                // 键必须两侧都可寻址；计算列在源库不存在，无法作为键
                throw ApiException.badRequest("组合键列 " + column
                        + " 是计算列，不能作为组合键（源库没有这一列）");
            }
        }
        // 缺省比对照样包含计算列：ETL 任务最重要的就是"算得对不对"
        List<String> comparedColumns = request.comparedColumns() == null || request.comparedColumns().isEmpty()
                ? comparableColumns
                : normalizeColumns(request.comparedColumns(), "比对列");
        for (String column : comparedColumns) {
            if (!comparableColumns.contains(column)) {
                throw ApiException.badRequest("比对列 " + column + " 不在该表的字段映射或计算列里");
            }
        }
        // 键列必须参与比对，否则「同键不同内容」永远发现不了
        for (String column : keyColumns) {
            if (!comparedColumns.contains(column)) {
                throw ApiException.badRequest("组合键列 " + column + " 必须包含在比对列里");
            }
        }

        int maxKeys = clamp(request.maxKeys(), DEFAULT_MAX_KEYS, 1, MAX_MAX_KEYS, "maxKeys");
        int shards = clamp(request.shards(), DEFAULT_SHARDS, 1, MAX_SHARDS, "shards");
        if (shards > 1 && isBlank(request.rangeColumn())) {
            throw ApiException.badRequest(
                    "分片核对必须指定范围列（rangeColumn）：平台需要它把表切成互不重叠的区间");
        }
        int sampleLimit = clamp(request.sampleLimit(), DEFAULT_SAMPLE_LIMIT, 1, MAX_SAMPLE_LIMIT, "sampleLimit");
        // 显式范围在创建时就校验一次，避免拖到执行阶段才发现参数错。
        // 注意：分片核对允许「只给范围列、不给起止值」——那种情况在执行时自动推导边界，
        // 所以这里只在用户确实给了起止值时才校验（否则会误报"必须提供范围起止值"）。
        if (!isBlank(request.rangeColumn())
                && (!isBlank(request.rangeStart()) || !isBlank(request.rangeEnd()))) {
            buildPredicate(request, document, route);
        }

        // R-6 / P4 §2.3：写入期间核对的"差异"很可能是延迟，不是错误。
        // 默认拒绝；显式 allowWhileWriting=true 才放行，并在结论里留痕。
        boolean writing = taskIsWriting(taskId);
        String settleNote = null;
        if (writing) {
            if (!Boolean.TRUE.equals(request.allowWhileWriting())) {
                throw ApiException.conflict("该任务正在写入（实时同步运行中，或最近一次运行结束不足 "
                        + reconcileProperties.settleSecondsOrDefault()
                        + " 秒）；此时核对会把正常延迟判成差异。建议等写入停止后再核对；"
                        + "确实要现在核对请传 allowWhileWriting=true（结论会标注存在写入活动）");
            }
            settleNote = "核对时存在写入活动（已显式确认），差异可能是延迟而非错误";
            log.warn("核对在写入活动期间执行：task={} table={} 提示={}", taskId, tableName, settleNote);
        }

        Instant now = Instant.now();
        ReconcileJobRecord job = new ReconcileJobRecord(
                "rec_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                taskId,
                task.name(),
                task.currentVersion(),
                tableName,
                route.sinkTable(),
                String.join(",", keyColumns),
                String.join(",", comparedColumns),
                blankToNull(request.rangeMode()),
                blankToNull(request.rangeColumn()),
                blankToNull(request.rangeStart()),
                blankToNull(request.rangeEnd()),
                maxKeys,
                sampleLimit,
                shards,
                ReconcileStatus.PENDING,
                0, 0, 0, 0, 0, 0, 0,
                false,
                WriteConcurrency.protectedBySequence(document),
                // 新建时还没比对过表结构：false 表示「未检查」，与「检查过且干净」不是一回事
                false, 0, 0,
                settleNote,
                now, null, null, now);
        repository.insert(job);
        auditLogRepository.record("RECONCILE_CREATE", "task", taskId,
                "job=" + job.id() + ",table=" + tableName + ",keys=" + job.keyColumns()
                        + ",shards=" + shards);
        return toView(job);
    }

    public ReconcileJobView start(String jobId) {
        ReconcileJobRecord job = requireJob(jobId);
        if (!job.status().terminal() && job.status() != ReconcileStatus.PENDING) {
            throw ApiException.conflict("核对已在执行或已结束（当前 " + job.status() + "）");
        }
        // 重新执行 = 完全重来：片与样本一并清掉，避免上一次的片结果混进本次汇总
        shardRepository.deleteByJob(jobId);
        repository.deleteDiffs(jobId);
        repository.deleteSchemaDiffs(jobId);
        repository.update(withJob(job, ReconcileStatus.RUNNING, "执行中",
                0, 0, 0, 0, 0, 0, 0, false, Instant.now(), null));
        executor.execute(() -> executeQuietly(jobId));
        return toView(requireJob(jobId));
    }

    /**
     * 断点续跑（B21）：**只重跑没成功的片**，成功片的统计与差异样本原样保留。
     *
     * <p>为什么不做成「再 start 一次」：start 会清空所有片与样本重新跑，
     * 那样 500 万行切成 10 片、跑到第 9 片失败时，前 8 片的成果全部作废。
     * 续跑的价值就在于「已经查过的不用再查」。
     */
    public ReconcileJobView retry(String jobId) {
        ReconcileJobRecord job = requireJob(jobId);
        if (!job.status().terminal()) {
            throw ApiException.conflict("核对尚未结束（当前 " + job.status() + "），无法重试");
        }
        List<ReconcileShardRecord> shards = shardRepository.findByJob(jobId);
        if (shards.isEmpty()) {
            // 没有片信息（单次核对或旧数据）：只能整体重来
            return start(jobId);
        }
        List<Integer> keep = shards.stream()
                .filter(shard -> shard.status() == ReconcileShardStatus.SUCCEEDED)
                .map(ReconcileShardRecord::shardIndex)
                .toList();
        for (ReconcileShardRecord shard : shards) {
            if (shard.status() != ReconcileShardStatus.SUCCEEDED) {
                shardRepository.resetForRetry(jobId, shard.shardIndex());
            }
        }
        repository.deleteDiffsNotInShards(jobId, keep);
        // 统计清零：结束时由片重新汇总，避免「上次的部分计数 + 本次的计数」重复累加
        repository.update(withJob(job, ReconcileStatus.RUNNING,
                "续跑中（保留 " + keep.size() + "/" + shards.size() + " 个成功片）",
                0, 0, 0, 0, 0, 0, 0, false, Instant.now(), null));
        auditLogRepository.record("RECONCILE_RETRY", "task", job.taskId(),
                "job=" + jobId + ",keptShards=" + keep.size());
        executor.execute(() -> executeQuietly(jobId));
        return toView(requireJob(jobId));
    }

    private void executeQuietly(String jobId) {
        try {
            execute(jobId);
        } catch (RuntimeException e) {
            log.warn("核对执行失败 job={}：{}", jobId, e.getMessage());
        }
    }

    /**
     * 执行核对：按片扫描 → 比对 → 落片结果 → **由片汇总**出作业级结论。
     *
     * <p>片是结果的唯一来源（见 ADR-0023）：作业级 missing/extra/field 都是片数字之和，
     * 因此续跑只重跑失败片也不会重复计数。
     */
    void execute(String jobId) {
        ReconcileJobRecord job = requireJob(jobId);
        try {
            TaskRecord task = taskService.require(job.taskId());
            // 用创建核对时记录的版本：任务可能在核对期间被编辑，报告必须说明比对依据
            TaskSpecDocument document = taskService.documentOfVersion(job.taskId(), job.taskVersion());
            TableRouteSpec route = document.routes().stream()
                    .filter(item -> item.sinkTable().equals(job.sinkTable()))
                    .findFirst()
                    .orElseThrow(() -> ApiException.badRequest("该表已不在任务配置里：" + job.sinkTable()));
            DataSourceRecord source = datasourceRepository.findById(document.sourceDatasourceId())
                    .orElseThrow(() -> ApiException.badRequest("源数据源不存在"));
            DataSourceRecord sink = datasourceRepository.findById(document.sinkDatasourceId())
                    .orElseThrow(() -> ApiException.badRequest("目标数据源不存在"));

            List<String> keyColumns = splitColumns(job.keyColumns());
            List<String> comparedColumns = splitColumns(job.comparedColumns());
            String password = decrypt(source);
            String sinkPassword = decrypt(sink);
            // B22：先比表结构再比数据。结构不兼容时数据比对的结论没有意义，
            // 但**仍然继续执行**——用户需要看到"数据本身差多少"与"结构哪里不对"两件事
            SchemaCheck schema = checkSchema(job, route, mappingsForSchemaCheck(route, job),
                    source, password, sink, sinkPassword);

            List<ReconcileShardRecord> shards = shardRepository.findByJob(jobId);
            if (shards.isEmpty()) {
                shards = planShards(job, source, password, sink, sinkPassword, route);
                shardRepository.insertAll(shards);
                shards = shardRepository.findByJob(jobId);
            }

            for (ReconcileShardRecord shard : shards) {
                if (shard.status() == ReconcileShardStatus.SUCCEEDED) {
                    continue; // 续跑：成功片不重跑
                }
                shardRepository.update(runShard(job, shard, shards.size(), source, password, sink,
                        sinkPassword, route, keyColumns, comparedColumns));
            }
            finish(job, schema);
        } catch (RuntimeException e) {
            repository.update(withJob(job, ReconcileStatus.FAILED, "执行失败：" + safeMessage(e),
                    0, 0, 0, 0, 0, 0, 0, false, job.startedAt(), Instant.now()));
            shardRepository.deleteByJob(jobId);
            throw e instanceof ApiException apiException ? apiException
                    : new IllegalStateException("核对失败：" + safeMessage(e), e);
        }
    }

    /**
     * 规划分片（B21）。
     *
     * <p>三种情况：
     * <ol>
     *   <li>未分片（{@code shardCount == 1}）：一个无范围谓词的片，等价于旧行为；</li>
     *   <li>给了范围起止值：按 {@code TIME/KEY} 切成 N 段（复用 {@code BackfillPlanner}，
     *       同一套标识符白名单与字面量生成，不另写拼接）；</li>
     *   <li>只给了范围列：向**两侧**取 {@code MIN/MAX} 再取并集后切 N 段自动推导。
     *       必须取并集，否则目标端超出源端范围的行永远不会被检查到（会漏报「多余键」）。</li>
     * </ol>
     */
    private List<ReconcileShardRecord> planShards(ReconcileJobRecord job, DataSourceRecord source,
                                                  String password, DataSourceRecord sink, String sinkPassword,
                                                  TableRouteSpec route) {
        Instant now = Instant.now();
        int count = Math.max(1, job.shardCount());
        if (count == 1) {
            return List.of(ReconcileShardRecord.planned(job.id(), 0, buildPredicateFromJob(job), now));
        }
        if (isBlank(job.rangeColumn())) {
            throw ApiException.badRequest(
                    "分片核对必须指定范围列（rangeColumn）：否则无法把表切成互不重叠的区间");
        }
        BackfillMode mode = isBlank(job.rangeMode()) || "TIME".equalsIgnoreCase(job.rangeMode())
                ? BackfillMode.TIME : BackfillMode.KEY;

        String start = job.rangeStart();
        String end = job.rangeEnd();
        if (isBlank(start) || isBlank(end)) {
            if (mode == BackfillMode.TIME) {
                // 时间列不做自动推导：数据库返回的时间文本格式因库而异，猜格式会静默错切
                throw ApiException.badRequest(
                        "时间范围分片必须同时提供 rangeStart/rangeEnd（如 2026-01-01T00:00:00）");
            }
            long[] bounds = numericBounds(job, source, password, sink, sinkPassword, route);
            start = String.valueOf(bounds[0]);
            // 2026-12-12：**不要在这里 +1**。规划器（BackfillPlanner.planByKey）现在统一把
            // "用户给的 end" 当**闭区间**、内部自行转成开区间；这里再 +1 会变成 +2，
            // 末片会多覆盖一行（幂等无害但越界），也让"自动推导"与"显式传参"两条路径语义不一致。
            end = String.valueOf(bounds[1]);
        }

        List<BackfillShardPlan> plans;
        try {
            plans = BackfillPlanner.plan(mode, job.rangeColumn(), start.trim(), end.trim(), count);
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("分片参数非法：" + e.getMessage());
        }
        List<ReconcileShardRecord> shards = new ArrayList<>(plans.size());
        for (BackfillShardPlan plan : plans) {
            shards.add(ReconcileShardRecord.planned(job.id(), plan.index(), plan.predicate(), now));
        }
        return shards;
    }

    /** 两侧取范围列极值再取并集（KEY 模式自动分片用）。 */
    private long[] numericBounds(ReconcileJobRecord job, DataSourceRecord source, String password,
                                 DataSourceRecord sink, String sinkPassword, TableRouteSpec route) {
        ReconcileRowSource.RangeBounds sourceBounds = sourceReader.bounds(
                new ReconcileRowSource.BoundsRequest(source, password, route.sourceTable(), job.rangeColumn()));
        ReconcileRowSource.RangeBounds sinkBounds = sinkReader.bounds(
                new ReconcileRowSource.BoundsRequest(sink, sinkPassword, route.sinkTable(), job.rangeColumn()));
        Long min = null;
        Long max = null;
        for (ReconcileRowSource.RangeBounds bounds : List.of(sourceBounds, sinkBounds)) {
            if (bounds == null || bounds.isEmpty()) {
                continue;
            }
            try {
                long low = Long.parseLong(bounds.min().trim());
                long high = Long.parseLong(bounds.max().trim());
                min = min == null ? low : Math.min(min, low);
                max = max == null ? high : Math.max(max, high);
            } catch (NumberFormatException e) {
                throw ApiException.badRequest("范围列 " + job.rangeColumn()
                        + " 不是整数，无法自动分片；请显式提供 rangeStart/rangeEnd（或改用时间范围分片）");
            }
        }
        if (min == null || max == null) {
            // 两侧都没有数据：没有可切的区间，直接给出可读原因而不是让规划器报「起始必须小于结束」
            throw ApiException.badRequest("两侧表都没有数据，无法推导分片范围（可先确认表名与库名）");
        }
        if (min.equals(max)) {
            // 只有一行数据：区间宽度为 0，规划器无法切分；退化为单片即可
            throw ApiException.badRequest("范围列只有单一取值（" + min + "），无法切分；请减少分片数或显式指定范围");
        }
        return new long[] {min, max};
    }

    /**
     * 构造**源侧**扫描请求：把计算列表达式与行过滤条件带上（P4）。
     *
     * <p>表达式只在 ETL 任务上出现，且来自绑定版本快照（不是用户输入的 SQL 片段）。
     * 非 ETL 任务返回的请求与原实现等价（表达式为空、谓词不变）。
     */
    private ReconcileRowSource.ScanRequest sourceScanRequest(
            ReconcileJobRecord job, TableRouteSpec route, DataSourceRecord source, String password,
            List<String> keyColumns, List<String> comparedColumns, String shardPredicate) {
        java.util.Map<String, String> expressions = java.util.Map.of();
        String predicate = shardPredicate;
        try {
            com.dataark.server.backfill.EtlBackfillRenderer.ComputedTexts texts =
                    etlRenderer.renderComputedTexts(source.id(), route);
            if (texts != null) {
                expressions = texts.expressions();
                predicate = sourcePredicate(shardPredicate, texts.filterSql());
            }
        } catch (RuntimeException e) {
            // 渲染失败必须让本片失败并保留原因：不允许"跳过计算列继续核"，
            // 那会把"核对不了"伪装成"核对通过"
            throw new IllegalStateException("计算列期望值渲染失败（任务 v" + job.taskVersion()
                    + "）：" + e.getMessage(), e);
        }
        return new ReconcileRowSource.ScanRequest(
                source, password, route.sourceTable(), keyColumns, comparedColumns, predicate,
                job.maxKeys(), expressions);
    }

    /**
     * 源侧谓词：分片条件 ∧ 行过滤条件（P4）。
     *
     * <p>两侧都必须加括号：filter 里一个 {@code OR} 就能让整片数据算错
     * （{@code a AND b OR c} ≠ {@code a AND (b OR c)}）。没有 filter 时**逐字符返回原分片谓词**，
     * 保证非 ETL 任务行为不变。
     */
    static String sourcePredicate(String shardPredicate, String filterSql) {
        if (filterSql == null || filterSql.isBlank()) {
            return shardPredicate;
        }
        String shard = shardPredicate == null || shardPredicate.isBlank() ? "1=1" : shardPredicate;
        return "(" + shard + ") AND (" + filterSql + ")";
    }

    /** 执行一个片：两侧扫描 → 比对 → 落样本 → 返回片结果。 */
    private ReconcileShardRecord runShard(ReconcileJobRecord job, ReconcileShardRecord shard, int shardCount,
                                          DataSourceRecord source, String password, DataSourceRecord sink,
                                          String sinkPassword, TableRouteSpec route,
                                          List<String> keyColumns, List<String> comparedColumns) {
        Instant startedAt = Instant.now();
        // 每片的样本预算：整体样本量不因分片数膨胀（否则 64 片会落 6400 条样本）
        int sampleBudget = Math.max(1, job.sampleLimit() / Math.max(1, shardCount));
        try {
            // P4：源侧要用「同一份 AST 快照」的表达式算期望值，并把行过滤条件加到源侧谓词上。
            // 目标端**不加** filter：它本来就只应包含过滤后的行（加了反而掩盖"该删没删"）。
            ReconcileRowSource.ScanRequest sourceRequest = sourceScanRequest(
                    job, route, source, password, keyColumns, comparedColumns, shard.predicate());
            ReconcileRowSource.ScanRequest sinkRequest = new ReconcileRowSource.ScanRequest(
                    sink, sinkPassword, route.sinkTable(), keyColumns, comparedColumns,
                    shard.predicate(), job.maxKeys());
            Comparison comparison;
            boolean truncated;
            if (sourceReader instanceof StreamingReconcileRowSource streamingSource
                    && sinkReader instanceof StreamingReconcileRowSource streamingSink) {
                // S2：大表核对走流式（目标端只留「键→行哈希」紧凑索引，源端不落表）
                StreamingScan streaming = compareStreaming(
                        streamingSource, streamingSink, sourceRequest, sinkRequest, comparedColumns, sampleBudget);
                comparison = streaming.comparison();
                truncated = streaming.truncated();
            } else {
                // 兼容路径：替身/桩只提供 scan()。与流式路径共用同一套计数语义（见 compare）
                ReconcileRowSource.ScanResult sourceResult = sourceReader.scan(sourceRequest);
                ReconcileRowSource.ScanResult sinkResult = sinkReader.scan(sinkRequest);
                comparison = compare(sourceResult.rows(), sinkResult.rows(), keyColumns,
                        comparedColumns, sampleBudget);
                truncated = sourceResult.truncated() || sinkResult.truncated();
            }
            repository.insertDiffs(comparison.diffs().stream()
                    .map(diff -> new ReconcileDiffRecord(
                            diff.id(), job.id(), diff.kind(), diff.keyValue(), diff.columnName(),
                            diff.sourceValue(), diff.sinkValue(), diff.createdAt()))
                    .toList(), shard.shardIndex());
            return new ReconcileShardRecord(
                    shard.id(), job.id(), shard.shardIndex(), shard.predicate(),
                    ReconcileShardStatus.SUCCEEDED,
                    comparison.sourceKeys(), comparison.sinkKeys(),
                    comparison.missingKeys(), comparison.extraKeys(), comparison.fieldDiffs(),
                    truncated,
                    shard.attempts() + 1, shard.lastError(),
                    startedAt, Instant.now(), shard.createdAt());
        } catch (RuntimeException e) {
            return new ReconcileShardRecord(
                    shard.id(), job.id(), shard.shardIndex(), shard.predicate(),
                    ReconcileShardStatus.FAILED,
                    0, 0, 0, 0, 0, false,
                    shard.attempts() + 1, safeMessage(e),
                    startedAt, Instant.now(), shard.createdAt());
        }
    }

    /**
     * 流式比对一个分片（S2）。
     *
     * <p>顺序刻意是「先目标端、后源端」：目标端要先建成索引，源端才能边读边判；
     * 反过来就得把源端全部留住，省不了内存。两侧各用一条独立连接，互不影响。
     *
     * <p>样本明细：缺失行用源端当场的值；**多余行与字段差异**的目标端值在收尾后
     * 再扫一次目标端补齐——只有真的存在差异时才付这次扫描的代价，
     * 全表一致（最常见）不会多扫一遍。
     */
    private StreamingScan compareStreaming(
            StreamingReconcileRowSource source,
            StreamingReconcileRowSource sink,
            ReconcileRowSource.ScanRequest sourceRequest,
            ReconcileRowSource.ScanRequest sinkRequest,
            List<String> comparedColumns,
            int sampleBudget) {
        StreamingComparison engine = new StreamingComparison(comparedColumns, sampleBudget);
        boolean sinkTruncated = sink.scanInto(sinkRequest, row -> {
            engine.sinkRow(row);
            return true;
        });
        boolean sourceTruncated = source.scanInto(sourceRequest, row -> {
            engine.sourceRow(row);
            return true;
        });
        StreamingComparison.Outcome outcome = engine.finish();
        if (outcome.sourceDuplicates() > 0 || outcome.sinkDuplicates() > 0) {
            // 键列不是唯一列时会走到这里：计数按「键集合」算，重复出现只算一次
            log.warn("核对样本存在重复键（源端 {} 次 / 目标端 {} 次），键列可能不是唯一列",
                    outcome.sourceDuplicates(), outcome.sinkDuplicates());
        }
        if (engine.needsSinkDetail()) {
            sink.scanInto(sinkRequest, row -> !engine.sinkDetailRow(row));
            engine.markSinkDetailDone();
        }
        return new StreamingScan(engine.toComparison(Instant.now()), sourceTruncated || sinkTruncated);
    }

    /** 流式比对结果：比对结论 + 是否截断。 */
    private record StreamingScan(Comparison comparison, boolean truncated) {
    }

    /**
     * schema 对比结果（B22）。
     *
     * @param checked  是否真的读到了两侧结构并比较过；false 时不能宣称「结构一致」
     * @param errors   结构性不兼容条数
     * @param warnings 容量收窄条数
     */
    record SchemaCheck(boolean checked, int errors, int warnings, List<SchemaComparator.Finding> findings) {

        static SchemaCheck notChecked(String reason) {
            return new SchemaCheck(false, 0, 0, List.of());
        }

        /** 追加到结论文案：必须让人一眼看出「结构有没有查、查到什么」。 */
        String describe() {
            if (!checked) {
                return "；**未做表结构检查**（读不到源或目标的表结构，"
                        + "本次结论只覆盖数据，列类型/精度差异未验证）";
            }
            if (errors == 0 && warnings == 0) {
                return "；表结构检查通过（映射列类型可兼容）";
            }
            StringBuilder text = new StringBuilder("；表结构存在差异：");
            if (errors > 0) {
                text.append(errors).append(" 项不兼容（缺列/类型族不同）");
            }
            if (errors > 0 && warnings > 0) {
                text.append("、");
            }
            if (warnings > 0) {
                text.append(warnings).append(" 项容量收窄（长度/精度，取决于实际数据）");
            }
            text.append("，明细见 schema 差异列表");
            return text.toString();
        }
    }

    /**
     * 解析该表**实际参与比对的目标列**。
     *
     * <p>任务未配置字段映射（{@code columns} 为空）表示「全列直通」：任务里没有列清单，
     * 但核对必须拿到具体列名才能校验键列、比对结构与拼 SELECT。因此这里按
     * **目标表全部列**展开为同名映射（源列名 = 目标列名），与直通写入的实际语义一致。
     *
     * <p>显式映射的任务原样返回，不额外读元数据：创建核对不该因为目标库抖动而变慢或失败。
     */
    private List<ColumnMapping> columnMappingsOf(TaskSpecDocument document, TableRouteSpec route) {
        if (!route.columns().isEmpty()) {
            return route.columns();
        }
        DataSourceRecord sink = datasourceRepository.findById(document.sinkDatasourceId())
                .orElseThrow(() -> ApiException.badRequest("目标数据源不存在：" + document.sinkDatasourceId()));
        TableSchema schema;
        try {
            schema = metadataService.readTableFor(sink, decrypt(sink), sinkTableName(route));
        } catch (RuntimeException e) {
            // 全列直通没有列清单可退回：读不到目标表结构就确定不了核对列，
            // 必须明确拒绝——不能拿空映射"通过"校验，那会让后续扫描在无列可用时失败
            throw ApiException.badRequest(
                    "该表未配置字段映射（全列直通），但读取目标表结构失败，无法确定核对列：" + safeMessage(e)
                            + "；请检查目标数据源连通性，或为该表配置显式字段映射");
        }
        if (schema == null || schema.columns().isEmpty()) {
            throw ApiException.badRequest("该表未配置字段映射（全列直通），且目标表结构为空，无法确定核对列");
        }
        return schema.columns().stream()
                .map(column -> new ColumnMapping(column.name(), column.name()))
                .toList();
    }

    /**
     * 执行阶段复用创建时解析出的列清单（已落在 {@code job.comparedColumns} 里），不再读一次元数据：
     * 结构检查与数据扫描必须基于同一份列清单，否则报告无法解释「按哪些列比的」。
     */
    private List<ColumnMapping> mappingsForSchemaCheck(TableRouteSpec route, ReconcileJobRecord job) {
        if (!route.columns().isEmpty()) {
            return route.columns();
        }
        return splitColumns(job.comparedColumns()).stream()
                .map(column -> new ColumnMapping(column, column))
                .toList();
    }

    /**
     * 比对两侧表结构（B22）。
     *
     * <p>读不到结构时**不报错、不阻断**：核对的核心价值仍是数据比对，
     * 因元数据权限/网络问题让整个核对失败是本末倒置。但结论必须如实标注
     * 「未做表结构检查」，不能让用户以为已经验证过类型。
     */
    private SchemaCheck checkSchema(ReconcileJobRecord job, TableRouteSpec route, List<ColumnMapping> mappings,
                                    DataSourceRecord source,
                                    String password, DataSourceRecord sink, String sinkPassword) {
        TableSchema sourceSchema;
        TableSchema sinkSchema;
        try {
            sourceSchema = metadataService.readTableFor(source, password, sourceTableName(route));
            sinkSchema = metadataService.readTableFor(sink, sinkPassword, sinkTableName(route));
        } catch (RuntimeException e) {
            log.warn("核对 job={} 读表结构失败，跳过 schema 检查：{}", job.id(), safeMessage(e));
            return SchemaCheck.notChecked(safeMessage(e));
        }
        if (sourceSchema == null || sinkSchema == null) {
            return SchemaCheck.notChecked("表结构为空");
        }
        List<SchemaComparator.Finding> findings =
                SchemaComparator.compare(mappings, sourceSchema, sinkSchema);
        // 元数据被截断（列数超上限）时结果不完整，不能报「检查通过」
        boolean truncated = sourceSchema.truncated() || sinkSchema.truncated();
        repository.deleteSchemaDiffs(job.id());
        repository.insertSchemaDiffs(job.id(), findings);
        int errors = (int) findings.stream()
                .filter(f -> f.severity() == SchemaComparator.Severity.ERROR).count();
        int warnings = findings.size() - errors;
        if (truncated) {
            log.warn("核对 job={} 表结构读取被截断，schema 结论可能不完整", job.id());
        }
        log.debug("核对 job={} schema 检查完成 errors={} warnings={}", job.id(), errors, warnings);
        return new SchemaCheck(true, errors, warnings, findings);
    }

    private static String sourceTableName(TableRouteSpec route) {
        return bareTable(route.sourceTable());
    }

    private static String sinkTableName(TableRouteSpec route) {
        return bareTable(route.sinkTable());
    }

    private static String bareTable(String qualified) {
        int dot = qualified.indexOf('.');
        return dot < 0 ? qualified : qualified.substring(dot + 1);
    }

    /**
     * 汇总所有片，写出作业级结论。
     *
     * <p>失败片**不计入**统计（它的结论是"未知"，不是 0）；只要有失败片，
     * 作业就只能是 FAILED —— 不能拿「已知片的和」冒充「全表结论」。
     */
    private void finish(ReconcileJobRecord job, SchemaCheck schema) {
        List<ReconcileShardRecord> shards = shardRepository.findByJob(job.id());
        long failed = shards.stream().filter(s -> s.status() == ReconcileShardStatus.FAILED).count();
        long pending = shards.stream().filter(s -> !s.status().terminal()).count();
        long sourceKeys = 0;
        long sinkKeys = 0;
        long missing = 0;
        long extra = 0;
        long field = 0;
        boolean truncated = false;
        for (ReconcileShardRecord shard : shards) {
            if (!shard.status().countsTowardTotals()) {
                continue;
            }
            sourceKeys += shard.sourceKeys();
            sinkKeys += shard.sinkKeys();
            missing += shard.missingKeys();
            extra += shard.extraKeys();
            field += shard.fieldDiffs();
            truncated = truncated || shard.truncated();
        }

        Instant now = Instant.now();
        if (failed > 0 || pending > 0) {
            // 必须把「为什么失败」带回作业消息：片级 lastError 用户得再查一次接口才能看到，
            // 而排查时第一眼要的正是这个原因
            String firstError = shards.stream()
                    .filter(s -> s.status() == ReconcileShardStatus.FAILED && s.lastError() != null)
                    .map(ReconcileShardRecord::lastError)
                    .findFirst()
                    .orElse("（片未执行）");
            // 结构不兼容时，扫描失败往往是**结果**而不是原因（例如目标表没这一列）。
            // 把根因提到最前面：否则用户看到一长串"读取数据失败"，
            // 要读到末尾才知道真正该改的是表结构。
            String structuralHint = schema.errors() > 0
                    ? "表结构不兼容（" + schema.errors() + " 项）很可能是分片失败的原因，建议先修表结构；"
                    : "";
            String message = structuralHint
                    + "部分分片未完成：失败 " + failed + " 片、未执行 " + pending
                    + " 片（共 " + shards.size() + " 片）；已完成的 " + (shards.size() - failed - pending)
                    + " 片合计——缺失键 " + missing + "，多余键 " + extra + "，字段差异 " + field
                    + "。首个失败原因：" + firstError
                    + "。**结论不完整**，请重试失败分片";
            repository.update(withSchema(job, schema.checked(), schema.errors(), schema.warnings(),
                    ReconcileStatus.FAILED, message + schema.describe(),
                    sourceKeys, sinkKeys, sourceKeys, sinkKeys, missing, extra, field, truncated,
                    job.startedAt(), now));
            auditLogRepository.record("RECONCILE_DONE", "task", job.taskId(),
                    "job=" + job.id() + ",status=FAILED,shards=" + shards.size()
                            + ",failed=" + failed + ",pending=" + pending);
            return;
        }

        Comparison comparison = new Comparison(sourceKeys, sinkKeys, missing, extra, field, List.of());
        boolean dataClean = missing == 0 && extra == 0 && field == 0;
        // 结构不兼容时不能判 SUCCEEDED：数据一致也说明不了什么（类型不同，比的可能不是一回事）
        ReconcileStatus status = dataClean && schema.errors() == 0
                ? ReconcileStatus.SUCCEEDED : ReconcileStatus.DIFF_FOUND;
        StringBuilder message = new StringBuilder(summary(comparison, truncated, job.sequenceProtected()));
        if (shards.size() > 1) {
            message.append("；本次按 ").append(shards.size()).append(" 个分片扫描");
        }
        message.append(schema.describe());
        repository.update(withSchema(job, schema.checked(), schema.errors(), schema.warnings(),
                status, message.toString(), sourceKeys, sinkKeys, sourceKeys, sinkKeys,
                missing, extra, field, truncated, job.startedAt(), now));
        auditLogRepository.record("RECONCILE_DONE", "task", job.taskId(),
                "job=" + job.id() + ",status=" + status + ",shards=" + shards.size()
                        + ",missing=" + missing + ",extra=" + extra + ",field=" + field
                        + ",schemaErrors=" + schema.errors() + ",schemaWarnings=" + schema.warnings());
        log.info("核对完成 job={} status={} shards={} missing={} extra={} field={} truncated={}"
                        + " schemaChecked={} schemaErrors={} schemaWarnings={}",
                job.id(), status, shards.size(), missing, extra, field, truncated,
                schema.checked(), schema.errors(), schema.warnings());
    }

    /** schema 差异明细（B22）：ERROR 排在前。 */
    public List<SchemaComparator.Finding> schemaDiffs(String jobId) {
        requireJob(jobId);
        return repository.findSchemaDiffs(jobId);
    }

    /** 片级进度（B21）：单片核对的作业在首次执行前没有片记录，返回空列表。 */
    public List<com.dataark.server.reconcile.dto.ReconcileShardView> shards(String jobId) {
        requireJob(jobId);
        return shardRepository.findByJob(jobId).stream()
                .map(shard -> new com.dataark.server.reconcile.dto.ReconcileShardView(
                        shard.shardIndex(), shard.predicate(), shard.status().name(),
                        shard.sourceKeys(), shard.sinkKeys(), shard.missingKeys(), shard.extraKeys(),
                        shard.fieldDiffs(), shard.truncated(), shard.attempts(), shard.lastError(),
                        shard.startedAt(), shard.endedAt()))
                .toList();
    }

    /** 复制作业并替换可变字段（record 字段多，集中在这里避免各处重复 30 个参数）。 */
    private static ReconcileJobRecord withJob(ReconcileJobRecord job, ReconcileStatus status, String message,
                                              long sourceRows, long sinkRows, long sourceKeys, long sinkKeys,
                                              long missing, long extra, long field, boolean truncated,
                                              Instant startedAt, Instant endedAt) {
        return withSchema(job, job.schemaChecked(), job.schemaErrors(), job.schemaWarnings(),
                status, message, sourceRows, sinkRows, sourceKeys, sinkKeys, missing, extra, field,
                truncated, startedAt, endedAt);
    }

    /** 同上，但同时替换 schema 结果（B22）。 */
    private static ReconcileJobRecord withSchema(ReconcileJobRecord job, boolean schemaChecked,
                                                 int schemaErrors, int schemaWarnings,
                                                 ReconcileStatus status, String message,
                                                 long sourceRows, long sinkRows, long sourceKeys,
                                                 long sinkKeys, long missing, long extra, long field,
                                                 boolean truncated, Instant startedAt, Instant endedAt) {
        return new ReconcileJobRecord(
                job.id(), job.taskId(), job.taskName(), job.taskVersion(), job.tableName(), job.sinkTable(),
                job.keyColumns(), job.comparedColumns(), job.rangeMode(), job.rangeColumn(),
                job.rangeStart(), job.rangeEnd(), job.maxKeys(), job.sampleLimit(), job.shardCount(),
                status, sourceRows, sinkRows, sourceKeys, sinkKeys, missing, extra, field, truncated,
                job.sequenceProtected(), schemaChecked, schemaErrors, schemaWarnings,
                message, job.createdAt(), startedAt, endedAt, Instant.now());
    }

    // ------------------------------------------------------------------ 比对核心

    /** 比对结果（计数 + 抽样差异）。 */
    record Comparison(
            long sourceKeys,
            long sinkKeys,
            long missingKeys,
            long extraKeys,
            long fieldDiffs,
            List<ReconcileDiffRecord> diffs) {
    }

    /**
     * 比对两侧扫描结果。
     *
     * <p>注意：计数是**完整**的（覆盖两侧扫描到的全部键），样本受 sampleLimit 限制。
     */
    /**
     * 两侧按主键比对（纯函数：不依赖实例状态，便于单测）。
     *
     * <p>NULL 语义：两侧同为 NULL 不算差异；NULL 与空串算差异（源端 NULL 被同步成 "" 是真实漂移）。
     */
    static Comparison compare(
            List<ReconcileRowSource.ScannedRow> sourceRows,
            List<ReconcileRowSource.ScannedRow> sinkRows,
            List<String> keyColumns,
            List<String> comparedColumns,
            int sampleLimit) {

        Map<String, ReconcileRowSource.ScannedRow> sourceMap = indexBy(sourceRows);
        Map<String, ReconcileRowSource.ScannedRow> sinkMap = indexBy(sinkRows);
        Instant now = Instant.now();
        List<ReconcileDiffRecord> diffs = new ArrayList<>();

        long missing = 0;
        for (Map.Entry<String, ReconcileRowSource.ScannedRow> entry : sourceMap.entrySet()) {
            if (!sinkMap.containsKey(entry.getKey())) {
                missing++;
                if (diffs.size() < sampleLimit) {
                    diffs.add(new ReconcileDiffRecord(0, null, ReconcileKind.MISSING, entry.getKey(),
                            null, valuesText(entry.getValue()), null, now));
                }
            }
        }
        long extra = 0;
        for (Map.Entry<String, ReconcileRowSource.ScannedRow> entry : sinkMap.entrySet()) {
            if (!sourceMap.containsKey(entry.getKey())) {
                extra++;
                if (diffs.size() < sampleLimit) {
                    diffs.add(new ReconcileDiffRecord(0, null, ReconcileKind.EXTRA, entry.getKey(),
                            null, null, valuesText(entry.getValue()), now));
                }
            }
        }

        long fieldDiffKeys = 0;
        for (Map.Entry<String, ReconcileRowSource.ScannedRow> entry : sourceMap.entrySet()) {
            ReconcileRowSource.ScannedRow sinkRow = sinkMap.get(entry.getKey());
            if (sinkRow == null) {
                continue;
            }
            ReconcileRowSource.ScannedRow sourceRow = entry.getValue();
            if (sourceRow.hash().equals(sinkRow.hash())) {
                continue;
            }
            fieldDiffKeys++;
            // 逐列找出差异（比整行哈希更可解释：告诉用户到底哪一列不一样）
            for (int index = 0; index < comparedColumns.size() && diffs.size() < sampleLimit; index++) {
                String sourceValue = valueAt(sourceRow, index);
                String sinkValue = valueAt(sinkRow, index);
                if (!java.util.Objects.equals(sourceValue, sinkValue)) {
                    diffs.add(new ReconcileDiffRecord(0, null, ReconcileKind.FIELD, entry.getKey(),
                            comparedColumns.get(index), sourceValue, sinkValue, now));
                }
            }
        }

        return new Comparison(sourceMap.size(), sinkMap.size(), missing, extra, fieldDiffKeys,
                List.copyOf(diffs));
    }

    private static Map<String, ReconcileRowSource.ScannedRow> indexBy(
            List<ReconcileRowSource.ScannedRow> rows) {
        Map<String, ReconcileRowSource.ScannedRow> map = new HashMap<>(Math.max(16, rows.size()));
        for (ReconcileRowSource.ScannedRow row : rows) {
            map.put(row.keyText(), row);
        }
        return map;
    }

    static String valueAt(ReconcileRowSource.ScannedRow row, int index) {
        return valueAt(row.values(), index);
    }

    /** 逐列取值（越界视为 null：两侧列数不一致时不编造值）。 */
    static String valueAt(List<String> values, int index) {
        return index >= values.size() ? null : values.get(index);
    }

    static String valuesText(ReconcileRowSource.ScannedRow row) {
        return valuesText(row.values());
    }

    /** 行值的可读文本（样本展示用）：{@code v1, v2}，NULL 显示为 {@code <null>}。 */
    static String valuesText(List<String> values) {
        return String.join(", ", values.stream().map(value -> value == null ? "<null>" : value).toList());
    }

    // ------------------------------------------------------------------ 查询

    public List<ReconcileJobView> list(String taskId) {
        taskService.require(taskId);
        return repository.findByTask(taskId).stream().map(this::toView).toList();
    }

    public ReconcileJobView get(String jobId) {
        return toView(requireJob(jobId));
    }

    public List<ReconcileDiffView> diffs(String jobId, String kind, int limit) {
        requireJob(jobId);
        ReconcileKind parsed = null;
        if (kind != null && !kind.isBlank()) {
            try {
                parsed = ReconcileKind.valueOf(kind.trim().toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw ApiException.badRequest("kind 只允许 MISSING / EXTRA / FIELD");
            }
        }
        int capped = Math.max(1, Math.min(limit, MAX_SAMPLE_LIMIT));
        return repository.findDiffs(jobId, parsed, capped).stream()
                .map(diff -> new ReconcileDiffView(
                        diff.id(), diff.kind().name(), diff.keyValue(), diff.columnName(),
                        diff.sourceValue(), diff.sinkValue()))
                .toList();
    }

    // ------------------------------------------------------------------ 工具

    /**
     * 全表残留扫描（P4 §6.5 第 5 维度）：**不带分片/范围谓词**地看目标端有哪些源端没有的键。
     *
     * <p>为什么单独提供：分片核对里的 {@code extraKeys} 只覆盖各片谓词之内。
     * 用户把过滤条件收紧、或改过范围列之后，**边界外的残留行**永远不会被发现，
     * 而它们恰恰是"该删没删"的那批数据。
     *
     * <p>与 {@link #scanExtraKeys} 的区别只有一个：谓词为空（源侧仍带 ETL filter——
     * 被过滤掉的行本来就不该出现在目标端）。其余（上限、截断语义、键文本）完全一致。
     *
     * <p>只读：不删任何数据。修复仍走既有 B29 两步确认流程。
     *
     * @param limit 本次最多扫描多少个键（触顶即 `truncated=true`，结论不完整）
     */
    public ExtraKeyScan scanExtraKeysFullTable(String jobId, int limit) {
        if (limit <= 0) {
            throw ApiException.badRequest("扫描上限必须为正数");
        }
        ReconcileJobRecord job = requireJob(jobId);
        return scanExtras(job, limit, false);
    }

    /**
     * B29：按核对作业自己的参数**重新扫描**，返回「当前确实多余」的键（源端没有、目标端有）。
     *
     * <p>为什么不复用已存的差异行：那张表只保存抽样（`sampleLimit`），删样本等于假装修完。
     *
     * <p>为什么不缓存：多余键会变——源端可能刚补回某条记录，目标端也可能刚被别的写入改过。
     * 删除必须基于**执行时刻**的复核结果（服务层在确认时还会再复核一次）。
     *
     * @param limit 本次最多扫描多少个键（调用方按平台上限传入，避免一次拉全表）
     * @return 复核结果；`truncated=true` 表示集合不完整，调用方**必须拒绝删除**
     */
    public ExtraKeyScan scanExtraKeys(String jobId, int limit) {
        if (limit <= 0) {
            throw ApiException.badRequest("扫描上限必须为正数");
        }
        ReconcileJobRecord job = requireJob(jobId);
        return scanExtras(job, limit, true);
    }

    /**
     * 多余的键集合（共享实现）。
     *
     * @param bounded {@code true} = 按作业自己的范围/分片谓词扫描（B29 修复用）；
     *                {@code false} = 全表扫描（P4 残留识别用，看边界外的残留）
     */
    private ExtraKeyScan scanExtras(ReconcileJobRecord job, int limit, boolean bounded) {
        // 用创建核对时冻结的版本：修复必须与核对基于同一份配置，否则删错行的风险由用户承担
        TaskSpecDocument document = taskService.documentOfVersion(job.taskId(), job.taskVersion());
        TableRouteSpec route = document.routes().stream()
                .filter(item -> item.sinkTable().equals(job.sinkTable()))
                .findFirst()
                .orElseThrow(() -> ApiException.badRequest("该表已不在任务配置里：" + job.sinkTable()));
        DataSourceRecord source = datasourceRepository.findById(document.sourceDatasourceId())
                .orElseThrow(() -> ApiException.badRequest("源数据源不存在"));
        DataSourceRecord sink = datasourceRepository.findById(document.sinkDatasourceId())
                .orElseThrow(() -> ApiException.badRequest("目标数据源不存在"));

        List<String> keyColumns = splitColumns(job.keyColumns());
        List<String> comparedColumns = splitColumns(job.comparedColumns());
        String password = decrypt(source);
        String sinkPassword = decrypt(sink);
        String predicate = bounded ? buildPredicateFromJob(job) : null;

        // 与分片扫描同一套口径：源侧带 ETL 表达式与行过滤条件。
        // 不带 filter 会把"本该被过滤掉的行"当成"源端仍然存在"，于是真正的残留行不会被判为多余键——
        // 少删是安全的，但会让用户在 filter 任务上永远修不掉残留（2026-12-11 一致性修正）。
        ReconcileRowSource.ScanResult sourceResult = sourceReader.scan(
                sourceScanRequest(job, route, source, password, keyColumns, comparedColumns, predicate));
        ReconcileRowSource.ScanResult sinkResult = sinkReader.scan(new ReconcileRowSource.ScanRequest(
                sink, sinkPassword, route.sinkTable(), keyColumns, comparedColumns, predicate, limit));

        Set<String> sourceKeys = new LinkedHashSet<>();
        for (ReconcileRowSource.ScannedRow row : sourceResult.rows()) {
            sourceKeys.add(row.keyText());
        }
        List<ExtraKeyScan.ExtraKey> extras = new ArrayList<>();
        for (ReconcileRowSource.ScannedRow row : sinkResult.rows()) {
            if (sourceKeys.contains(row.keyText())) {
                continue;
            }
            List<String> values = row.values() == null ? List.of() : row.values();
            List<String> keyValues = values.size() >= keyColumns.size()
                    ? values.subList(0, keyColumns.size())
                    : values;
            // 不能 List.copyOf：可空列的 NULL 是正常值，copyOf 遇 null 会抛 NPE（现场 2026-12-04）
            extras.add(new ExtraKeyScan.ExtraKey(row.keyText(),
                    java.util.Collections.unmodifiableList(new ArrayList<>(keyValues)),
                    java.util.Collections.unmodifiableList(new ArrayList<>(values))));
        }
        return new ExtraKeyScan(job.id(), job.taskId(), job.sinkTable(), keyColumns,
                List.copyOf(extras), sinkResult.rows().size(),
                sourceResult.truncated() || sinkResult.truncated());
    }

    /**
     * 任务当前是否处于「正在写入」状态（settle 未满足）。
     *
     * <p>判定口径刻意**保守且可解释**，只回答两个能确定的问题：
     * <ol>
     *   <li>有活跃运行（RUNNING/SUBMITTING/QUEUED…）→ 一定在写；</li>
     *   <li>最近一次运行结束不足 settleSeconds → 可能还在落地最后几批。</li>
     * </ol>
     * 读不到运行记录时按"未在写入"处理（核对本身是只读的，不该因为读不到运行历史而完全不可用），
     * 但会在日志里留一行，避免把"查不到"当成"确认静默"。
     */
    boolean taskIsWriting(String taskId) {
        try {
            if (runRepository.findActive(taskId).isPresent()) {
                return true;
            }
            List<com.dataark.server.task.run.RunRecord> runs = runRepository.findByTask(taskId);
            Instant threshold = Instant.now().minusSeconds(reconcileProperties.settleSecondsOrDefault());
            return runs.stream()
                    .map(com.dataark.server.task.run.RunRecord::endedAt)
                    .filter(java.util.Objects::nonNull)
                    .anyMatch(endedAt -> endedAt.isAfter(threshold));
        } catch (RuntimeException e) {
            log.debug("settle 判定读不到运行状态（task={}）：{}", taskId, e.getMessage());
            return false;
        }
    }

    private ReconcileJobRecord requireJob(String jobId) {
        return repository.findById(jobId)
                .orElseThrow(() -> ApiException.notFound("核对作业不存在: " + jobId));
    }

    private ReconcileJobView toView(ReconcileJobRecord job) {
        // 口径出处（P4 §2.4）：版本快照不可变，所以这些值永远代表"本作业依据的那一版"。
        // 读不到（历史作业的版本被清掉）时降级为 0/null，不因为报告字段读不到就让整个接口失败。
        boolean etlEnabled = false;
        int etlRulesVersion = 0;
        String specChecksum = null;
        boolean rulesChanged = false;
        try {
            com.dataark.server.task.TaskService.EtlProvenance provenance =
                    taskService.etlProvenance(job.taskId(), job.taskVersion());
            etlEnabled = provenance.etlEnabled();
            etlRulesVersion = provenance.etlRulesVersion();
            specChecksum = provenance.checksum();
            TaskRecord current = taskService.require(job.taskId());
            if (current.currentVersion() != job.taskVersion()) {
                // 只比版本号不够：同一版本号不会变，但任务被改过就会产生新版本；
                // 这里再用 checksum 兜一次，防止"版本号相同但内容被重建"的历史数据
                try {
                    com.dataark.server.task.TaskService.EtlProvenance latest =
                            taskService.etlProvenance(job.taskId(), current.currentVersion());
                    rulesChanged = specChecksum != null && !specChecksum.equals(latest.checksum());
                } catch (RuntimeException ignored) {
                    rulesChanged = true;
                }
            }
        } catch (RuntimeException e) {
            log.debug("核对报告读不到版本口径（job={}）：{}", job.id(), e.getMessage());
        }
        return new ReconcileJobView(
                job.id(), job.taskId(), job.taskName(), job.taskVersion(), job.tableName(), job.sinkTable(),
                splitColumns(job.keyColumns()), splitColumns(job.comparedColumns()),
                job.rangeMode(), job.rangeColumn(), job.rangeStart(), job.rangeEnd(),
                job.status().name(), job.sourceRows(), job.sinkRows(), job.sourceKeys(), job.sinkKeys(),
                job.missingKeys(), job.extraKeys(), job.fieldDiffs(), job.truncated(),
                job.sequenceProtected(), job.schemaChecked(), job.schemaErrors(), job.schemaWarnings(),
                etlEnabled, etlRulesVersion, specChecksum, rulesChanged,
                job.message(), job.maxKeys(), job.sampleLimit(),
                job.shardCount(), job.createdAt(), job.startedAt(), job.endedAt(), job.updatedAt());
    }

    /** 结论摘要：必须把「未完整核对」和「未配 sequence 列」这两件限制说清楚。 */
    static String summary(Comparison comparison, boolean truncated, boolean sequenceProtected) {
        StringBuilder text = new StringBuilder();
        boolean clean = comparison.missingKeys() == 0 && comparison.extraKeys() == 0
                && comparison.fieldDiffs() == 0;
        text.append(clean ? "未发现差异" : "发现差异");
        text.append("（缺失键 ").append(comparison.missingKeys())
                .append("，多余键 ").append(comparison.extraKeys())
                .append("，字段差异 ").append(comparison.fieldDiffs()).append(" 个键）");
        if (truncated) {
            text.append("；注意：已达到扫描上限，**未完整核对**——上述计数只覆盖已扫描的键前缀，"
                    + "不能当作全表结论");
        }
        if (!sequenceProtected) {
            text.append("；该任务未配置 sequence 列，若曾与实时同步并发写入或发生乱序，")
                    .append("差异可能是历史写入造成（见 ADR-0013/0014）");
        }
        return text.toString();
    }

    private String buildPredicate(CreateReconcileRequest request, TaskSpecDocument document,
                                  TableRouteSpec route) {
        if (isBlank(request.rangeColumn())) {
            return null;
        }
        return predicate(request.rangeMode(), request.rangeColumn(), request.rangeStart(), request.rangeEnd());
    }

    private String buildPredicateFromJob(ReconcileJobRecord job) {
        if (isBlank(job.rangeColumn())) {
            return null;
        }
        return predicate(job.rangeMode(), job.rangeColumn(), job.rangeStart(), job.rangeEnd());
    }

    /** 复用补数分片规划器的谓词生成（同一套标识符白名单与字面量处理，不另写拼接）。 */
    private String predicate(String mode, String column, String start, String end) {
        if (isBlank(column)) {
            return null;
        }
        if (isBlank(start) || isBlank(end)) {
            throw ApiException.badRequest("指定范围列时必须同时提供范围起止值");
        }
        BackfillMode parsed = isBlank(mode) || "TIME".equalsIgnoreCase(mode)
                ? BackfillMode.TIME : BackfillMode.KEY;
        try {
            List<BackfillShardPlan> plans = BackfillPlanner.plan(parsed, column, start.trim(), end.trim(), 1);
            return plans.get(0).predicate();
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("范围参数非法：" + e.getMessage());
        }
    }

    private static List<String> normalizeColumns(List<String> columns, String label) {
        if (columns == null || columns.isEmpty()) {
            throw ApiException.badRequest(label + "不能为空");
        }
        Set<String> unique = new LinkedHashSet<>();
        for (String column : columns) {
            String value = requireText(column, label);
            unique.add(value);
        }
        return List.copyOf(unique);
    }

    private static List<String> splitColumns(String joined) {
        if (joined == null || joined.isBlank()) {
            return List.of();
        }
        return List.of(joined.split(","));
    }

    private static int clamp(Integer value, int fallback, int min, int max, String label) {
        if (value == null) {
            return fallback;
        }
        if (value < min || value > max) {
            throw ApiException.badRequest(label + " 必须在 " + min + "-" + max + " 之间");
        }
        return value;
    }

    private String decrypt(DataSourceRecord datasource) {
        EncryptedSecret secret = datasourceRepository.findSecret(datasource.id())
                .orElseThrow(() -> ApiException.badRequest("数据源缺少凭据：" + datasource.name()));
        return secretCipher.decrypt(datasource.id(), secret);
    }

    private static String requireText(String value, String label) {
        if (value == null || value.isBlank()) {
            throw ApiException.badRequest(label + "不能为空");
        }
        return value.trim();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String safeMessage(RuntimeException e) {
        String message = e.getMessage();
        if (message == null || message.isBlank()) {
            return e.getClass().getSimpleName();
        }
        return message.length() > 300 ? message.substring(0, 300) + "…" : message;
    }
}
