package com.dataark.server.recovery;

import com.dataark.server.common.audit.ActorContext;
import com.dataark.server.common.audit.AuditLogRepository;
import com.dataark.server.recovery.RecoveryItemRecord.RecoveryItemSource;
import com.dataark.server.recovery.RecoveryItemRecord.RecoveryItemStatus;
import com.dataark.server.recovery.RecoveryJobRecord.RecoveryJobStatus;
import com.dataark.server.task.TaskRecord;
import com.dataark.server.task.TaskService;
import com.dataark.server.task.dto.RunView;
import com.dataark.server.task.run.RunLostRepository;
import com.dataark.server.task.run.RunStatus;
import com.dataark.server.task.run.TaskRunService;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

/**
 * 作业恢复的候选查询与**会话执行**（ADR-0057 / B69 A1 + A2）。
 *
 * <p>三条硬规则，代码里都在守：
 * <ol>
 *   <li><b>创建会话不提交任何作业</b>：只落计划，必须再 {@code start} 一次（决策 1）。</li>
 *   <li><b>没有恢复源就不提交</b>：明细置 {@code NEED_DECISION}，等人确认后才走全量重扫
 *       （决策 2）。平台不替人做"重读整张表"的决定。</li>
 *   <li><b>提交走既有入口</b> {@link TaskRunService#submit(String, String)}：准入、排队、审计
 *       一个都不跳过；恢复不是特权通道（决策 4）。</li>
 * </ol>
 */
@Service
public class RecoveryService {

    private static final Logger log = LoggerFactory.getLogger(RecoveryService.class);

    /** 目前唯一策略：按 checkpoint → 同版本保存点 → 无 的顺序（决策 2）。 */
    static final String STRATEGY_CHECKPOINT_FIRST = "CHECKPOINT_FIRST";

    private final RecoveryRepository repository;
    private final RunLostRepository lostRepository;
    private final TaskRunService runService;
    private final TaskService taskService;
    private final AuditLogRepository auditLogRepository;
    private final Executor recoveryExecutor;

    public RecoveryService(RecoveryRepository repository,
                           RunLostRepository lostRepository,
                           TaskRunService runService,
                           TaskService taskService,
                           AuditLogRepository auditLogRepository,
                           @Qualifier("recoveryExecutor") Executor recoveryExecutor) {
        this.repository = repository;
        this.lostRepository = lostRepository;
        this.runService = runService;
        this.taskService = taskService;
        this.auditLogRepository = auditLogRepository;
        this.recoveryExecutor = recoveryExecutor;
    }

    // ------------------------------------------------------------------ A1：候选

    /** 当前所有可恢复候选（无则空列表，不返回 null，也不拿假数据凑数）。 */
    public List<RecoveryCandidate> candidates() {
        return lostRepository.findRecoverable().stream()
                .map(RecoveryService::toCandidate)
                .toList();
    }

    /** 把原始行判成候选：恢复源优先级 + 需要人看见的说明。 */
    static RecoveryCandidate toCandidate(RunLostRepository.LostRow row) {
        Choice choice = chooseSource(row);

        List<String> notes = new ArrayList<>();
        boolean versionChanged = row.taskVersion() != row.currentVersion();
        if (versionChanged) {
            notes.add("丢失时是 v" + row.taskVersion() + "，当前是 v" + row.currentVersion()
                    + "：恢复会按当前版本提交，字段映射或目标表可能已变，请先确认");
        }
        if (RecoveryCandidate.SOURCE_CHECKPOINT.equals(choice.source())) {
            // ADR-0057「未验证」第 2 条：checkpoint 由集群侧解析，平台容器没有挂这个目录
            notes.add("checkpoint 路径由 Flink 集群解析（平台容器未挂载该目录，不做本地存在性校验）");
        }
        if (RecoveryCandidate.SOURCE_NONE.equals(choice.source())) {
            notes.add("没有可用的 checkpoint 或同版本保存点：只能全量重扫"
                    + "（会重读整张表，期间该表数据滞后），需要你确认后才执行");
        }

        return new RecoveryCandidate(
                row.taskId(),
                row.taskName(),
                row.runId(),
                row.lostAt(),
                row.fromStatus(),
                row.taskVersion(),
                row.currentVersion(),
                versionChanged,
                choice.source(),
                choice.path(),
                choice.action(),
                List.copyOf(notes));
    }

    /**
     * 三级恢复源（决策 2）：checkpoint → 同版本保存点 → 无。
     *
     * <p>纯函数，便于钉住优先级：能单测就不靠集成测试猜。
     */
    static Choice chooseSource(RunLostRepository.LostRow row) {
        if (notBlank(row.checkpointPath())) {
            return new Choice(RecoveryCandidate.SOURCE_CHECKPOINT, row.checkpointPath().trim(),
                    RecoveryCandidate.ACTION_RESUME);
        }
        if (notBlank(row.savepointPath())) {
            return new Choice(RecoveryCandidate.SOURCE_SAVEPOINT, row.savepointPath().trim(),
                    RecoveryCandidate.ACTION_RESUME);
        }
        return new Choice(RecoveryCandidate.SOURCE_NONE, null, RecoveryCandidate.ACTION_NEED_DECISION);
    }

    // ------------------------------------------------------------------ A2：会话

    /**
     * 创建恢复会话：**只做计划，不提交任何作业**。
     *
     * <p>同一时刻只允许一个未结束会话（库里有部分唯一索引兜底）。两个会话并行抢同一批任务，
     * 进度会互相覆盖，也会把「谁在恢复」这件事变得说不清。
     */
    public RecoveryJobView create() {
        repository.findUnfinishedJob().ifPresent(existing -> {
            throw com.dataark.server.common.api.ApiException.conflict(
                    "已有未结束的恢复会话（" + existing.id() + "，状态 " + existing.status()
                            + "）：请先启动或取消它，避免两个会话抢同一批任务");
        });

        List<RecoveryCandidate> candidates = candidates();
        if (candidates.isEmpty()) {
            throw com.dataark.server.common.api.ApiException.conflict(
                    "当前没有可恢复的作业：没有作业被判定为「在 Flink 中已不存在」");
        }

        Instant now = Instant.now();
        String jobId = "rec_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String actor = ActorContext.current();

        List<RecoveryItemRecord> items = candidates.stream()
                .map(candidate -> new RecoveryItemRecord(
                        0L,
                        jobId,
                        candidate.taskId(),
                        candidate.taskName(),
                        candidate.lostRunId(),
                        RecoveryItemSource.valueOf(candidate.source()),
                        candidate.sourcePath(),
                        candidate.currentVersion(),
                        RecoveryItemStatus.PENDING,
                        null,
                        null,
                        null))
                .toList();

        repository.insertJob(new RecoveryJobRecord(
                jobId, RecoveryJobStatus.PENDING, STRATEGY_CHECKPOINT_FIRST, items.size(),
                0, 0, 0, actor, "已计划 " + items.size() + " 个任务；尚未提交任何作业",
                now, null, null));
        repository.insertItems(items);
        auditLogRepository.record("RECOVERY_CREATE", "recovery_job", jobId,
                "items=" + items.size() + ",strategy=" + STRATEGY_CHECKPOINT_FIRST);
        log.info("恢复会话已创建 job={} items={} actor={}", jobId, items.size(), actor);
        return view(jobId);
    }

    /**
     * 启动会话：抢占启动权后丢给**单线程**执行器，接口立即返回。
     *
     * <p>为什么不在这里同步跑：提交一次最长 180 秒，几十个任务会把这个 HTTP 请求挂死。
     * 进度落在明细表里，页面轮询即可。
     */
    public RecoveryJobView start(String jobId) {
        RecoveryJobRecord job = requireJob(jobId);
        if (!job.status().unfinished() && job.status() != RecoveryJobStatus.INTERRUPTED) {
            throw com.dataark.server.common.api.ApiException.conflict(
                    "会话状态为 " + job.status() + "，不能启动（只有 PENDING / INTERRUPTED 可启动）");
        }
        if (!repository.claimStart(jobId, Instant.now())) {
            // 并发点两次 start：只有一个能把状态改成 RUNNING
            throw com.dataark.server.common.api.ApiException.conflict(
                    "会话已被启动或状态已变化，请刷新后再看进度");
        }
        auditLogRepository.record("RECOVERY_START", "recovery_job", jobId, "strategy=" + job.strategy());
        try {
            recoveryExecutor.execute(() -> execute(jobId));
        } catch (RejectedExecutionException e) {
            repository.finishJob(jobId, RecoveryJobStatus.INTERRUPTED, 0, 0, countPending(jobId),
                    "执行器拒绝任务，请稍后重新启动", Instant.now());
            throw com.dataark.server.common.api.ApiException.conflict("恢复执行器忙，请稍后重新启动");
        }
        return view(jobId);
    }

    /**
     * 执行循环：逐条提交，单线程串行。
     *
     * <p>每条都重新读一次会话状态：人可能在跑到一半时取消，取消后不应继续提交下一个任务。
     */
    void execute(String jobId) {
        log.info("恢复会话开始执行 job={}", jobId);
        for (RecoveryItemRecord item : repository.findPendingItems(jobId)) {
            RecoveryJobRecord current = repository.findJob(jobId).orElse(null);
            if (current == null || current.status() != RecoveryJobStatus.RUNNING) {
                log.info("恢复会话已不在运行态（{}），停止推进 job={}",
                        current == null ? "已删除" : current.status(), jobId);
                break;
            }
            Outcome outcome = submitOne(item);
            repository.settleItem(item.id(), outcome.status(), outcome.runId(), outcome.message(),
                    Instant.now(), outcome.source());
            if (outcome.status() == RecoveryItemStatus.FAILED) {
                auditLogRepository.recordFailure("RECOVERY_ITEM_FAILED", "task", item.taskId(),
                        "job=" + jobId + ",item=" + item.id() + "," + outcome.message());
            } else {
                auditLogRepository.record("RECOVERY_ITEM_DONE", "task", item.taskId(),
                        "job=" + jobId + ",item=" + item.id() + ",status=" + outcome.status()
                                + (outcome.runId() == null ? "" : ",run=" + outcome.runId()));
            }
        }
        finishWithCounts(jobId);
        log.info("恢复会话结束 job={}", jobId);
    }

    /** 单条任务的处理：判资格 → 提交 → 归状态。**不抛异常**（一条失败不能中断整个会话）。 */
    private Outcome submitOne(RecoveryItemRecord item) {
        if (item.source() == RecoveryItemSource.NONE) {
            return new Outcome(RecoveryItemStatus.NEED_DECISION, null,
                    "没有可用的 checkpoint 或同版本保存点：全量重扫会重读整张表，等人工确认", null);
        }

        TaskRecord task;
        try {
            task = taskService.require(item.taskId());
        } catch (RuntimeException e) {
            return new Outcome(RecoveryItemStatus.SKIPPED, null, "任务已不存在，跳过", null);
        }
        // 计划之后任务又被编辑过：旧恢复源对应的是旧映射，不能拿它去套新结构
        if (task.currentVersion() != item.taskVersion()) {
            return new Outcome(RecoveryItemStatus.SKIPPED, null,
                    "任务在计划后从 v" + item.taskVersion() + " 变为 v" + task.currentVersion()
                            + "：本次不提交，请重新生成恢复会话", null);
        }

        // B2：先判恢复源是否还在。平台现在挂了 savepoints/checkpoints 两个卷，
        // `file://` 路径可以真的查（目录 + _metadata），不必等 Flink 提交失败才发现。
        // 只有 file:// 能查；分布式路径 checked=false，照旧交给 Flink 判断。
        //
        // 防御：来源不是 NONE 却没有路径，说明计划本身有问题（不该发生）。
        // 这时**绝不能**当成"没路径=全量重扫"提交出去——那正好是决策 2 禁止的行为。
        if (item.sourcePath() == null || item.sourcePath().isBlank()) {
            return new Outcome(RecoveryItemStatus.NEED_DECISION, null,
                    "计划里没有恢复源路径（数据异常）：请重新生成恢复会话；"
                            + "若确认要全量重扫，请走「确认全量重扫」并填写原因", null);
        }
        String staleReason = staleStatePathReason(item.sourcePath());
        if (staleReason != null) {
            return degrade(item, staleReason);
        }

        return submitWith(item, item.source(), item.sourcePath());
    }

    /**
     * 恢复源失效时的降级（B2 三级顺序的最后一级）。
     *
     * <p>顺序：checkpoint 失效 → 退到同版本保存点；保存点也没有/也失效 → **需人工决定**。
     * 绝不因为"状态文件没了"就静默改成全量重扫——那要重读整张表，得由人点头（决策 2）。
     */
    private Outcome degrade(RecoveryItemRecord item, String staleReason) {
        if (item.source() == RecoveryItemSource.CHECKPOINT) {
            java.util.Optional<String> savepoint =
                    lostRepository.findActiveSavepoint(item.taskId(), item.taskVersion());
            if (savepoint.isPresent()) {
                // 保存点也要预检：两个都失效时不该再白提交一次
                String savepointStale = staleStatePathReason(savepoint.get());
                if (savepointStale == null) {
                    String reason = "checkpoint 已失效（" + staleReason + "），改用同版本保存点重试";
                    Outcome retried = submitWith(item, RecoveryItemSource.SAVEPOINT, savepoint.get());
                    return new Outcome(retried.status(), retried.runId(),
                            reason + "；" + retried.message(), RecoveryItemSource.SAVEPOINT);
                }
                return new Outcome(RecoveryItemStatus.NEED_DECISION, null,
                        "checkpoint 与保存点都已失效（checkpoint：" + staleReason
                                + "；保存点：" + savepointStale + "）：只能全量重扫（重读整张表），"
                                + "请确认后执行", null);
            }
        }
        return new Outcome(RecoveryItemStatus.NEED_DECISION, null,
                "恢复源已失效（" + staleReason + "）：没有其他可用状态，只能全量重扫（重读整张表），"
                        + "请确认后执行", null);
    }

    /** 用指定恢复源提交一次。返回的 Outcome 可能不带 source（由调用方决定是否改写）。 */
    private Outcome submitWith(RecoveryItemRecord item, RecoveryItemSource source, String path) {
        try {
            RunView run = runService.submit(item.taskId(), path);
            if (run.status() == RunStatus.QUEUED) {
                // 容量不足进了队列：这不算失败，drainQueue 会推进
                return new Outcome(RecoveryItemStatus.QUEUED, run.id(),
                        "已提交但容量不足，排队中：" + run.message(), source);
            }
            if (run.status() == RunStatus.FAILED) {
                // 兜底：预检放过了但提交时文件没了（或分布式路径，平台查不了）。
                // Flink 的原话是 "Cannot find checkpoint or savepoint file/directory"。
                if (looksLikeMissingStateFile(run.message())) {
                    return new Outcome(RecoveryItemStatus.NEED_DECISION, run.id(),
                            "Flink 报状态文件不存在：" + run.message() + "；需要人工决定是否全量重扫", null);
                }
                return new Outcome(RecoveryItemStatus.FAILED, run.id(), run.message(), source);
            }
            return new Outcome(RecoveryItemStatus.SUBMITTED, run.id(), "已提交：" + run.status(), source);
        } catch (com.dataark.server.common.api.ApiException e) {
            // 409（已有活跃运行等）属于"这次不适用"，跳过并说明；其余（400 配置错）算失败
            RecoveryItemStatus status = e.status() == org.springframework.http.HttpStatus.CONFLICT
                    ? RecoveryItemStatus.SKIPPED
                    : RecoveryItemStatus.FAILED;
            return new Outcome(status, null, e.getMessage(), source);
        } catch (RuntimeException e) {
            return new Outcome(RecoveryItemStatus.FAILED, null,
                    "提交异常：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()),
                    source);
        }
    }

    /**
     * 恢复源路径是否已失效；null 表示"没发现失效"（或平台无能力判断）。
     *
     * <p>只对 `file://` 有结论：复用 {@link com.dataark.server.task.engine.SavepointPaths#preflight}，
     * 它会真的查目录与 `_metadata`。分布式 scheme 返回 checked=false，这里一律放行——
     * 平台没有对应客户端，不能凭"看不到"就否决一个合法路径（ADR-0026 的取舍）。
     */
    private String staleStatePathReason(String path) {
        if (path == null || path.isBlank()) {
            return null;
        }
        try {
            var preflight = com.dataark.server.task.engine.SavepointPaths.preflight(path, null);
            if (preflight.checked() && !preflight.usable()) {
                // detail() 已写明「目录不存在 / 缺少 _metadata」这类可行动的原因
                return preflight.detail();
            }
            return null;
        } catch (RuntimeException e) {
            // 路径格式非法（理论上不会，路径来自平台自己的记录）→ 当作失效，交给降级逻辑
            return "路径不合法：" + e.getMessage();
        }
    }

    /**
     * Flink 找不到状态文件时的原文特征（兜底用，不作为唯一判据）。
     *
     * <p>刻意只认这两条**足够具体**的措辞：`does not exist` 太宽——"源表不存在"这类提交错误
     * 也会命中，把真正的失败伪装成"需人工决定"。漏判的代价只是记成 FAILED（如实），
     * 误判的代价却是把一个真故障藏进 NEED_DECISION。
     */
    private static boolean looksLikeMissingStateFile(String message) {
        if (message == null) {
            return false;
        }
        String lower = message.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("cannot find checkpoint or savepoint")
                || lower.contains("filenotfoundexception");
    }

    /** 人在看到「需要决定」后确认全量重扫（决策 2 的唯一出口）。 */
    public RecoveryJobView confirmFullRestart(String jobId, long itemId, String reason) {
        requireJob(jobId);
        RecoveryItemRecord item = repository.findItem(itemId)
                .orElseThrow(() -> com.dataark.server.common.api.ApiException.notFound(
                        "恢复明细不存在: " + itemId));
        if (!item.jobId().equals(jobId)) {
            throw com.dataark.server.common.api.ApiException.badRequest("该明细不属于此会话");
        }
        if (item.status() != RecoveryItemStatus.NEED_DECISION) {
            throw com.dataark.server.common.api.ApiException.conflict(
                    "只有「需人工决定」的明细可以确认全量重扫（当前 " + item.status() + "）");
        }
        if (reason == null || reason.isBlank()) {
            throw com.dataark.server.common.api.ApiException.badRequest(
                    "必须填写原因：审计要回答「为什么选择全量重扫」");
        }

        // 先提交再改状态：提交失败时明细仍是 NEED_DECISION，可以再确认一次
        RunView run;
        try {
            run = runService.submit(item.taskId(), null);
        } catch (com.dataark.server.common.api.ApiException e) {
            throw e;
        } catch (RuntimeException e) {
            throw com.dataark.server.common.api.ApiException.conflict("全量重扫提交失败：" + e.getMessage());
        }
        RecoveryItemStatus status = run.status() == RunStatus.QUEUED
                ? RecoveryItemStatus.QUEUED
                : run.status() == RunStatus.FAILED
                ? RecoveryItemStatus.FAILED
                : RecoveryItemStatus.SUBMITTED;
        repository.settleItem(itemId, status, run.id(), "已确认全量重扫：" + reason + "；run=" + run.id(),
                Instant.now(), RecoveryItemSource.FULL_RESTART);
        auditLogRepository.record("RECOVERY_FULL_RESTART", "task", item.taskId(),
                "job=" + jobId + ",item=" + itemId + ",reason=" + reason + ",run=" + run.id());
        finishWithCounts(jobId, true);
        return view(jobId);
    }

    /** 取消：剩余未执行的条目置 SKIPPED，不留在 PENDING 里假装"还会跑"。 */
    public RecoveryJobView cancel(String jobId) {
        RecoveryJobRecord job = requireJob(jobId);
        if (!job.status().unfinished()) {
            throw com.dataark.server.common.api.ApiException.conflict(
                    "会话状态为 " + job.status() + "，不能取消");
        }
        Instant now = Instant.now();
        repository.skipPendingItems(jobId, "会话被取消，未执行", now);
        repository.finishJob(jobId, RecoveryJobStatus.CANCELED,
                countBy(jobId, RecoveryItemStatus.SUBMITTED, RecoveryItemStatus.QUEUED),
                countBy(jobId, RecoveryItemStatus.FAILED),
                countBy(jobId, RecoveryItemStatus.SKIPPED, RecoveryItemStatus.NEED_DECISION),
                "会话被取消：已提交的不回滚，未执行的未提交", now);
        auditLogRepository.record("RECOVERY_CANCEL", "recovery_job", jobId, "剩余条目未提交");
        return view(jobId);
    }

    /** 平台启动时调用：把上次进程遗留的 RUNNING 收成 INTERRUPTED（线程已不在，不能假装在跑）。 */
    public int markInterruptedOnStartup() {
        int changed = repository.markInterruptedOnStartup(
                "平台重启打断：进程内的执行线程已不存在；明细保留，可再次启动继续",
                Instant.now());
        if (changed > 0) {
            log.warn("启动时发现 {} 个恢复会话处于 RUNNING，已收敛为 INTERRUPTED", changed);
        }
        return changed;
    }

    public RecoveryJobView job(String jobId) {
        requireJob(jobId);
        return view(jobId);
    }

    public List<RecoveryJobView> recent(int limit) {
        return repository.findRecent(Math.max(1, Math.min(limit, 50))).stream()
                .map(job -> view(job.id()))
                .toList();
    }

    // ------------------------------------------------------------------ 内部

    private RecoveryJobRecord requireJob(String jobId) {
        return repository.findJob(jobId)
                .orElseThrow(() -> com.dataark.server.common.api.ApiException.notFound(
                        "恢复会话不存在: " + jobId));
    }

    /** 按库里的明细重算计数后收尾——内存计数与库不一致时，以库为准。 */
    private void finishWithCounts(String jobId) {
        finishWithCounts(jobId, false);
    }

    private void finishWithCounts(String jobId, boolean keepStatus) {
        RecoveryJobRecord job = requireJob(jobId);
        int succeeded = countBy(jobId, RecoveryItemStatus.SUBMITTED, RecoveryItemStatus.QUEUED);
        int failed = countBy(jobId, RecoveryItemStatus.FAILED);
        int skipped = countBy(jobId, RecoveryItemStatus.SKIPPED, RecoveryItemStatus.NEED_DECISION);
        int needDecision = countBy(jobId, RecoveryItemStatus.NEED_DECISION);

        RecoveryJobStatus status = job.status();
        if (!keepStatus) {
            status = job.status() == RecoveryJobStatus.CANCELED
                    ? RecoveryJobStatus.CANCELED
                    : RecoveryJobStatus.COMPLETED;
        }
        String message = "已提交 " + succeeded + " 条（含排队），失败 " + failed + " 条，跳过 " + skipped + " 条"
                + (needDecision > 0 ? "；其中 " + needDecision + " 条需人工决定是否全量重扫（未提交）" : "");
        repository.finishJob(jobId, status, succeeded, failed, skipped, message,
                status.terminal() ? Instant.now() : job.endedAt());
    }

    private int countBy(String jobId, RecoveryItemStatus... statuses) {
        int count = 0;
        for (RecoveryItemRecord item : repository.findItems(jobId)) {
            for (RecoveryItemStatus status : statuses) {
                if (item.status() == status) {
                    count++;
                    break;
                }
            }
        }
        return count;
    }

    private int countPending(String jobId) {
        return repository.findPendingItems(jobId).size();
    }

    private RecoveryJobView view(String jobId) {
        RecoveryJobRecord job = requireJob(jobId);
        List<RecoveryJobView.Item> items = repository.findItems(jobId).stream()
                .map(item -> new RecoveryJobView.Item(
                        item.id(), item.taskId(), item.taskName(), item.lostRunId(),
                        item.source().name(), item.sourcePath(), item.taskVersion(),
                        item.status().name(), item.runAfter(), item.message()))
                .toList();
        return new RecoveryJobView(
                job.id(), job.status().name(), job.strategy(), job.total(), job.succeeded(),
                job.failed(), job.skipped(), job.actor(), job.message(),
                job.createdAt(), job.startedAt(), job.endedAt(), items);
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    /** 恢复源判定结果。 */
    record Choice(String source, String path, String action) {
    }

    /**
     * 单条处理结果（内部用，不对外暴露）。
     *
     * @param source 非 null 表示要改写明细的恢复源（降级时 checkpoint → 保存点）
     */
    private record Outcome(RecoveryItemStatus status, String runId, String message,
                           RecoveryItemSource source) {
    }
}
