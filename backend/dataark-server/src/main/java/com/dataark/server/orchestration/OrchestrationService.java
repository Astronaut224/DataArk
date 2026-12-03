package com.dataark.server.orchestration;

import com.dataark.server.backfill.BackfillJobRecord;
import com.dataark.server.backfill.BackfillRepository;
import com.dataark.server.backfill.BackfillService;
import com.dataark.server.backfill.BackfillStatus;
import com.dataark.server.backfill.dto.CreateBackfillRequest;
import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.audit.AuditLogRepository;
import com.dataark.server.task.dto.RunView;
import com.dataark.server.task.run.RunStatus;
import com.dataark.server.task.run.TaskRunService;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 「暂停实时 → 补数 → 恢复」编排（B18，见 ADR-0031）。
 *
 * <p>为什么需要它：没有 sequence 列的任务不允许实时与补数并发写（ADR-0014 实测旧值会覆盖新值），
 * 用户只能手工串三步。手工串的问题不是麻烦，而是**容易停在中间**：
 * 停了忘了起（同步断流很久没人发现）、或补数还在跑就起实时（数据回退）。
 *
 * <p>设计上的三条硬约束：
 * <ol>
 *   <li><b>不自动开始</b>：创建后是 {@code PENDING}，必须显式 {@code confirm} 才会去停生产同步；</li>
 *   <li><b>失败必须补偿</b>：一旦停过实时，后续任何失败都要尽力把它恢复——
 *       宁可留下"补数没跑成"，也不能留下"同步一直停着"；</li>
 *   <li><b>推进靠巡检</b>：每轮只做"下一步"，不做长时间阻塞调用；
 *       进程重启后从 status 继续，不需要人工重启编排（与 B02 同源思路）。</li>
 * </ol>
 */
@Service
public class OrchestrationService {

    private static final Logger log = LoggerFactory.getLogger(OrchestrationService.class);

    private final OrchestrationRepository repository;
    private final TaskRunService runService;
    private final BackfillService backfillService;
    private final BackfillRepository backfillRepository;
    private final AuditLogRepository auditLogRepository;

    public OrchestrationService(OrchestrationRepository repository, TaskRunService runService,
                                BackfillService backfillService,
                                BackfillRepository backfillRepository,
                                AuditLogRepository auditLogRepository) {
        this.repository = repository;
        this.runService = runService;
        this.backfillService = backfillService;
        this.backfillRepository = backfillRepository;
        this.auditLogRepository = auditLogRepository;
    }

    /** 创建一个编排（PENDING，需 confirm 才开始）。 */
    public OrchestrationView create(String taskId, CreateBackfillRequest request, int taskVersion) {
        repository.findActive(taskId).ifPresent(active -> {
            throw ApiException.conflict("该任务已有进行中的编排（" + active.id() + "，状态 "
                    + active.status() + "）；请等待结束或先取消");
        });
        Instant now = Instant.now();
        OrchestrationRecord record = new OrchestrationRecord(
                OrchestrationRepository.newId(), taskId, taskVersion,
                OrchestrationStatus.PENDING, writeJson(request),
                null, null, null, null,
                "待确认：确认后将停止实时同步 → 执行补数 → 恢复实时同步",
                false, now, now, null);
        repository.insert(record);
        auditLogRepository.record("ORCHESTRATION_CREATE", "task", taskId,
                "orchestration=" + record.id() + ",table=" + request.tableName());
        log.info("编排已创建 task={} id={}", taskId, record.id());
        return view(record);
    }

    /** 人工确认并开始（第一步是停实时）。 */
    public OrchestrationView confirm(String id) {
        OrchestrationRecord record = require(id);
        if (record.status() != OrchestrationStatus.PENDING) {
            throw ApiException.conflict("只有待确认（PENDING）的编排可以开始，当前 "
                    + record.status());
        }
        OrchestrationRecord updated = record.copy(OrchestrationStatus.PAUSING,
                "已确认，正在停止实时同步", null, null, null, null, null, null);
        repository.update(updated);
        auditLogRepository.record("ORCHESTRATION_CONFIRM", "task", record.taskId(),
                "orchestration=" + id);
        return view(advance(updated));
    }

    /** 取消编排：取消补数并尽力恢复实时（不能留下停止的同步）。 */
    public OrchestrationView cancel(String id) {
        OrchestrationRecord record = require(id);
        if (record.status().terminal()) {
            throw ApiException.conflict("编排已结束（" + record.status() + "），无需取消");
        }
        cancelBackfillIfAny(record);
        OrchestrationRecord updated = record.copy(OrchestrationStatus.CANCELED,
                "已取消编排", null, null, null, null, null, Instant.now());
        repository.update(updated);
        // 补偿：取消也要把实时恢复回来
        String note = restoreRealtime(updated);
        OrchestrationRecord finalRecord = updated.copy(null, "已取消编排" + note,
                null, null, null, null, true, null);
        repository.update(finalRecord);
        auditLogRepository.record("ORCHESTRATION_CANCEL", "task", record.taskId(),
                "orchestration=" + id + note);
        return view(finalRecord);
    }

    /** 恢复失败后的重试（FAILED_RESUME 专用）。 */
    public OrchestrationView retryResume(String id) {
        OrchestrationRecord record = require(id);
        if (record.status() != OrchestrationStatus.FAILED_RESUME) {
            throw ApiException.conflict("只有恢复失败（FAILED_RESUME）的编排可以重试，当前 "
                    + record.status());
        }
        // 清空 resumeRunId 后重新提交：旧的那条 run 已经是 FAILED，不能再拿来判断
        OrchestrationRecord resuming = record.forRetry();
        repository.update(resuming);
        return view(advance(resuming));
    }

    public OrchestrationView get(String id) {
        return view(require(id));
    }

    public List<OrchestrationView> listByTask(String taskId) {
        return repository.findByTask(taskId).stream().map(this::view).toList();
    }

    /**
     * 推进所有进行中的编排（定时任务入口），返回本轮推进了几条。
     *
     * <p>单条失败不能中断整轮：编排之间互不相关，一条坏数据不该让其它任务也停摆。
     */
    public int tick() {
        int advanced = 0;
        for (OrchestrationRecord record : repository.findActiveAll()) {
            try {
                OrchestrationRecord before = record;
                OrchestrationRecord after = advance(record);
                if (after.status() != before.status()) {
                    advanced++;
                }
            } catch (RuntimeException e) {
                log.warn("编排推进失败 id={} status={}: {}", record.id(), record.status(),
                        e.getMessage());
            }
        }
        return advanced;
    }

    /**
     * 推进一步。
     *
     * <p>每个分支只做"能立刻做完的那一步"，把耗时的部分交给下一轮——
     * 这样单轮巡检不会被一个慢补数卡住。
     */
    OrchestrationRecord advance(OrchestrationRecord record) {
        // 连续推进「不需要等外部系统」的转移（例如 PAUSING 发现实时早就停了 → 直接开补数），
        // 但每一步都是幂等且状态已落库的，所以设个上限防止意外死循环
        OrchestrationRecord current = record;
        for (int step = 0; step < 5; step++) {
            OrchestrationRecord next = advanceOnce(current);
            if (next.status() == current.status()) {
                return next;
            }
            current = next;
            if (current.status().terminal()) {
                return current;
            }
        }
        return current;
    }

    private OrchestrationRecord advanceOnce(OrchestrationRecord record) {
        return switch (record.status()) {
            case PENDING -> record;
            case PAUSING -> advancePausing(record);
            case PAUSED -> startOrCheckBackfill(record);
            case BACKFILLING -> checkBackfill(record);
            // 补数成功后直接进入恢复：这一步以前漏了，会让编排永远停在 BACKFILL_DONE
            case BACKFILL_DONE -> startResume(record);
            case RESUMING -> checkResume(record);
            default -> record;
        };
    }

    /** 停实时：没有活跃 run 就直接进入补数阶段。 */
    private OrchestrationRecord advancePausing(OrchestrationRecord record) {
        Optional<RunView> active = activeRun(record.taskId());
        if (active.isEmpty()) {
            OrchestrationRecord paused = record.copy(OrchestrationStatus.PAUSED,
                    "没有活跃的实时同步，直接进入补数", null, null, null, null, null, null);
            repository.update(paused);
            return paused;
        }
        // 注意：PAUSED 状态由上面的 advance() 循环继续推进到补数，不需要等下一轮巡检
        RunView run = active.get();
        if (run.status() == RunStatus.STOPPING) {
            // 已经在停：等它收敛（由 B02 巡检把状态推到终态）
            return record;
        }
        try {
            RunView stopped = runService.stop(run.id());
            // 保存点路径可能已经拿到（B14），也可能要等巡检补回（B18 的另一条链路）
            OrchestrationRecord updated = record.copy(OrchestrationStatus.PAUSING,
                    "正在停止实时运行 " + run.id(),
                    run.id(), blankToNull(stopped.savepointPath()), null, null, null, null);
            repository.update(updated);
            return updated;
        } catch (RuntimeException e) {
            // 停不下来说明实时还在跑：这是失败路径，必须保证不停在中间状态
            return failBackfill(record, "停止实时同步失败：" + e.getMessage());
        }
    }

    /** PAUSED：实时已停（或本来没跑）→ 创建并启动补数。 */
    private OrchestrationRecord startOrCheckBackfill(OrchestrationRecord record) {
        // 先确认实时真的停干净了（STOPPED/CANCELED/FAILED 或根本没有活跃 run）
        Optional<RunView> active = activeRun(record.taskId());
        if (active.isPresent() && active.get().status().active()) {
            OrchestrationRecord waiting = record.copy(OrchestrationStatus.PAUSING,
                    "等待实时同步完全停止（当前 " + active.get().status() + "）",
                    active.get().id(), null, null, null, null, null);
            repository.update(waiting);
            return waiting;
        }

        if (record.backfillJobId() != null) {
            // 已建过补数：只看状态（幂等，避免重复创建）
            return checkBackfill(record);
        }

        try {
            CreateBackfillRequest request = readJson(record.requestJson());
            var job = backfillService.create(record.taskId(), request);
            var started = backfillService.start(job.id());
            OrchestrationRecord updated = record.copy(OrchestrationStatus.BACKFILLING,
                    "补数已启动：" + started.id(),
                    null, savepointOf(record, active), started.id(), null, null, null);
            repository.update(updated);
            auditLogRepository.record("ORCHESTRATION_BACKFILL_START", "task", record.taskId(),
                    "orchestration=" + record.id() + ",backfill=" + started.id());
            return updated;
        } catch (RuntimeException e) {
            return failBackfill(record, "启动补数失败：" + e.getMessage());
        }
    }

    /** BACKFILLING：补数结束就往下走；失败的走补偿。 */
    private OrchestrationRecord checkBackfill(OrchestrationRecord record) {
        BackfillJobRecord job = backfillRepository.findJob(record.backfillJobId()).orElse(null);
        if (job == null) {
            return failBackfill(record, "补数作业不存在：" + record.backfillJobId());
        }
        if (!job.status().terminal()) {
            return record;
        }
        if (job.status() == BackfillStatus.SUCCEEDED) {
            OrchestrationRecord done = record.copy(OrchestrationStatus.BACKFILL_DONE,
                    "补数完成，准备恢复实时同步：" + job.message(),
                    null, null, null, null, null, null);
            repository.update(done);
            return done;
        }
        return failBackfill(record, "补数未成功（" + job.status() + "）：" + job.message());
    }

    /** RESUMING：看恢复出来的 run 是否跑起来了。 */
    private OrchestrationRecord checkResume(OrchestrationRecord record) {
        if (record.resumeRunId() == null) {
            return startResume(record);
        }
        RunView run;
        try {
            run = runService.get(record.resumeRunId());
        } catch (RuntimeException e) {
            return failResume(record, "查询恢复后的运行失败：" + e.getMessage());
        }
        if (run.status() == RunStatus.RUNNING) {
            OrchestrationRecord done = record.copy(OrchestrationStatus.SUCCEEDED,
                    "已完成：补数成功且实时同步已恢复（run=" + run.id() + "）",
                    null, null, null, null, null, Instant.now());
            repository.update(done);
            auditLogRepository.record("ORCHESTRATION_SUCCEEDED", "task", record.taskId(),
                    "orchestration=" + record.id() + ",run=" + run.id());
            return done;
        }
        if (run.status().terminal()) {
            return failResume(record, "恢复后的运行已结束（" + run.status() + "）：" + run.message());
        }
        return record;
    }

    private OrchestrationRecord startResume(OrchestrationRecord record) {
        try {
            // 有保存点就续跑（不重做全量快照），没有就当作首次提交
            RunView run = record.savepointPath() == null
                    ? runService.submit(record.taskId(), null)
                    : runService.resume(record.taskId(), record.savepointPath());
            OrchestrationRecord updated = record.copy(OrchestrationStatus.RESUMING,
                    "正在恢复实时同步（run=" + run.id() + "）",
                    null, null, null, run.id(), null, null);
            repository.update(updated);
            auditLogRepository.record("ORCHESTRATION_RESUME", "task", record.taskId(),
                    "orchestration=" + record.id() + ",run=" + run.id()
                            + ",savepoint=" + record.savepointPath());
            return updated;
        } catch (RuntimeException e) {
            return failResume(record, "恢复实时同步失败：" + e.getMessage());
        }
    }

    /**
     * 补数失败：**先补偿恢复实时**，再落定状态。
     *
     * <p>这是本类最重要的行为：「补数没跑成」是可接受的（能重跑），
     * 「同步一直停着」不可接受（数据静默断流）。所以失败路径优先恢复实时。
     */
    private OrchestrationRecord failBackfill(OrchestrationRecord record, String reason) {
        String note = restoreRealtime(record);
        OrchestrationRecord failed = record.copy(OrchestrationStatus.FAILED_BACKFILL,
                reason + note, null, null, null, null, true, Instant.now());
        repository.update(failed);
        auditLogRepository.recordFailure("ORCHESTRATION_FAILED_BACKFILL", "task", record.taskId(),
                "orchestration=" + record.id() + "," + reason + note);
        log.warn("编排补数失败 task={} id={}: {}{}", record.taskId(), record.id(), reason, note);
        return failed;
    }

    /** 恢复失败：最严重的状态，明确要求人工介入。 */
    private OrchestrationRecord failResume(OrchestrationRecord record, String reason) {
        OrchestrationRecord failed = record.copy(OrchestrationStatus.FAILED_RESUME,
                reason + "；实时同步当前**未运行**，请人工处理后重试（POST /orchestrations/{id}/retry-resume）",
                null, null, null, null, true, Instant.now());
        repository.update(failed);
        auditLogRepository.recordFailure("ORCHESTRATION_FAILED_RESUME", "task", record.taskId(),
                "orchestration=" + record.id() + "," + reason);
        log.error("编排恢复失败 task={} id={}: 实时同步未运行，需人工介入：{}",
                record.taskId(), record.id(), reason);
        return failed;
    }

    /**
     * 尽力恢复实时（失败补偿）。
     *
     * @return 附在消息后面的说明；抛异常也会转成说明文字，绝不向上抛
     */
    private String restoreRealtime(OrchestrationRecord record) {
        try {
            Optional<RunView> active = activeRun(record.taskId());
            if (active.isPresent() && (active.get().status() == RunStatus.RUNNING
                    || active.get().status() == RunStatus.SUBMITTING)) {
                return "；实时同步已在运行，无需恢复";
            }
            if (active.isPresent() && active.get().status() == RunStatus.STOPPING) {
                return "；实时同步仍在停止中，未重复恢复";
            }
            try {
                String savepoint = record.savepointPath();
                RunView run = savepoint == null
                        ? runService.submit(record.taskId(), null)
                        : runService.resume(record.taskId(), savepoint);
                auditLogRepository.record("ORCHESTRATION_COMPENSATE_RESUME", "task",
                        record.taskId(), "orchestration=" + record.id() + ",run=" + run.id());
                return "；已补偿恢复实时同步（run=" + run.id() + "）";
            } catch (RuntimeException e) {
                return "；**补偿恢复实时同步也失败**：" + e.getMessage() + "，请立即人工处理";
            }
        } catch (RuntimeException e) {
            return "；补偿恢复实时同步时出错：" + e.getMessage() + "，请立即人工处理";
        }
    }

    private void cancelBackfillIfAny(OrchestrationRecord record) {
        if (record.backfillJobId() == null) {
            return;
        }
        try {
            BackfillJobRecord job = backfillRepository.findJob(record.backfillJobId()).orElse(null);
            if (job != null && !job.status().terminal()) {
                backfillService.cancel(job.id());
            }
        } catch (RuntimeException e) {
            log.warn("取消编排时取消补数失败 backfill={}: {}", record.backfillJobId(), e.getMessage());
        }
    }

    private String savepointOf(OrchestrationRecord record, Optional<RunView> active) {
        if (record.savepointPath() != null) {
            return record.savepointPath();
        }
        // 停实时时若已拿到保存点，记录里就有了；没有就留空（恢复时会重做全量快照）
        return active.map(RunView::savepointPath).orElse(null);
    }

    private Optional<RunView> activeRun(String taskId) {
        return runService.listActive().stream()
                .filter(run -> run.taskId().equals(taskId))
                .filter(run -> run.status().active())
                .findFirst();
    }

    private OrchestrationRecord require(String id) {
        return repository.findById(id)
                .orElseThrow(() -> ApiException.notFound("编排不存在: " + id));
    }

    private OrchestrationView view(OrchestrationRecord record) {
        return new OrchestrationView(
                record.id(), record.taskId(), record.taskVersion(), record.status(),
                record.pausedRunId(), record.savepointPath(), record.backfillJobId(),
                record.resumeRunId(), record.message(), record.createdAt(), record.updatedAt(),
                record.finishedAt());
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper MAPPER =
            new com.fasterxml.jackson.databind.ObjectMapper()
                    .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
                    .disable(com.fasterxml.jackson.databind.SerializationFeature
                            .WRITE_DATES_AS_TIMESTAMPS);

    private static String writeJson(CreateBackfillRequest request) {
        try {
            return MAPPER.writeValueAsString(request);
        } catch (Exception e) {
            throw ApiException.badRequest("补数参数无法序列化：" + e.getMessage());
        }
    }

    private static CreateBackfillRequest readJson(String json) {
        try {
            return MAPPER.readValue(json, CreateBackfillRequest.class);
        } catch (Exception e) {
            throw ApiException.badRequest("编排保存的补数参数无法解析：" + e.getMessage());
        }
    }
}
