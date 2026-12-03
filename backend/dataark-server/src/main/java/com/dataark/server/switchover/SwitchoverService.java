package com.dataark.server.switchover;

import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.audit.AuditLogRepository;
import com.dataark.server.config.SwitchoverProperties;
import com.dataark.server.task.TaskRecord;
import com.dataark.server.task.TaskService;
import com.dataark.server.task.engine.CdcEngineClient;
import com.dataark.server.task.run.RunRecord;
import com.dataark.server.task.run.RunRepository;
import com.dataark.server.task.run.RunStatus;
import com.dataark.server.task.run.TaskRunService;
import com.dataark.server.task.spec.TaskSpecDocument;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 配置升级「先起后停」切换（B04）。
 *
 * <p><b>它解决什么</b>：过去升级任务配置只能「先停再起」，切换窗口内该表停止同步。
 * 现在新版本先起，旧作业继续跑，等新作业稳定（settle 窗口）后再优雅停止旧作业——
 * 窗口内**始终至少有一个作业在同步**。
 *
 * <p><b>代价与前提</b>：两个作业会同时写同一张 Doris 表，因此**必须配置 sequence 列**
 * （ADR-0013/0014 实测：没有 sequence 时迟到的旧值会覆盖新值）。没有配置就直接拒绝，
 * 并给出「配 sequence」或「仍用先停再起」两条出路——不做“看起来能用”的降级。
 *
 * <p><b>失败方向永远是安全侧</b>：新作业起不来/挂了/被取消 → 中止切换，**旧作业继续跑**；
 * 只有「旧作业已经在停、但停不干净」才判 FAILED（两个作业同时在跑，必须人工介入）。
 *
 * <p>推进由 {@link SwitchoverScheduler} 每 10 秒驱动一次，状态全部落库，进程重启可继续。
 */
@Service
public class SwitchoverService {

    private static final Logger log = LoggerFactory.getLogger(SwitchoverService.class);

    private final SwitchoverRepository repository;
    private final RunRepository runRepository;
    private final TaskRunService runService;
    private final TaskService taskService;
    private final CdcEngineClient engineClient;
    private final AuditLogRepository auditLogRepository;
    private final SwitchoverProperties properties;

    public SwitchoverService(
            SwitchoverRepository repository,
            RunRepository runRepository,
            TaskRunService runService,
            TaskService taskService,
            CdcEngineClient engineClient,
            AuditLogRepository auditLogRepository,
            SwitchoverProperties properties) {
        this.repository = repository;
        this.runRepository = runRepository;
        this.runService = runService;
        this.taskService = taskService;
        this.engineClient = engineClient;
        this.auditLogRepository = auditLogRepository;
        this.properties = properties;
    }

    // ------------------------------------------------------------------ 对外操作

    /** 创建切换（PENDING，不启动任何作业——启动第二个写作业需要人再确认一次）。 */
    public SwitchoverView create(String taskId, CreateSwitchoverRequest request) {
        TaskRecord task = taskService.require(taskId);
        if (!engineClient.configured()) {
            throw ApiException.conflict(
                    "CDC 引擎未配置：请设置 dataark.engine.flink-cdc-home / flink-home / flink-rest-url 后再切换");
        }
        TaskSpecDocument document = taskService.currentDocument(taskId);
        if (isBlank(document.sequenceColumn())) {
            throw ApiException.conflict(
                    "该任务未配置 sequence 列，不能「先起后停」：两个作业会同时写同一张 Doris 表，"
                            + "没有 sequence 保护时迟到的旧值会覆盖新值（ADR-0013/0014 实测）。"
                            + "两条出路：① 在任务里配置 sequenceColumn 后重试；"
                            + "② 仍用「先停再起」（切换窗口内该表停止同步）。");
        }
        repository.findActive(taskId).ifPresent(active -> {
            throw ApiException.conflict("该任务已有进行中的切换（" + active.id() + "，状态 "
                    + active.status() + "）；请等待结束或先取消");
        });
        RunRecord previous = runRepository.findActive(taskId).orElseThrow(() -> ApiException.conflict(
                "该任务当前没有运行中的作业，没有「旧作业」可切换；请直接提交新版本"));
        if (previous.status() != RunStatus.RUNNING) {
            throw ApiException.conflict(
                    "旧作业当前状态是 " + previous.status() + "（不是 RUNNING），切换没有意义；"
                            + "请等它运行起来，或直接处理该 run");
        }
        if (task.currentVersion() <= previous.taskVersion()) {
            throw ApiException.conflict(
                    "当前版本 v" + task.currentVersion() + " 不高于正在运行的 v" + previous.taskVersion()
                            + "；请先修改任务配置（产生新版本）再切换，否则两个作业跑的是同一份配置");
        }

        int settle = request == null || request.settleSeconds() == null
                ? properties.settleSeconds() : request.settleSeconds();
        if (settle <= 0) {
            throw ApiException.badRequest("settleSeconds 必须为正数（秒）");
        }

        Instant now = Instant.now();
        SwitchoverRecord record = new SwitchoverRecord(
                SwitchoverRepository.newId(), taskId, task.currentVersion(), previous.id(), null,
                SwitchoverStatus.PENDING, settle, null, null, false,
                "待确认：确认后将**先启动**新版本 v" + task.currentVersion()
                        + "（旧作业 run=" + previous.id() + " 继续运行），稳定 " + settle
                        + " 秒后再停止旧作业；确认前不产生任何副作用",
                now, now, null);
        repository.insert(record);
        auditLogRepository.record("SWITCHOVER_CREATE", "task", taskId,
                "switchover=" + record.id() + ",fromVersion=" + previous.taskVersion()
                        + ",toVersion=" + task.currentVersion() + ",settle=" + settle + "s");
        log.info("切换已创建 task={} id={} from v{} to v{}", taskId, record.id(),
                previous.taskVersion(), task.currentVersion());
        return view(record);
    }

    /** 确认开始：第一步是**启动新版本**（旧作业不动）。 */
    public SwitchoverView confirm(String id) {
        SwitchoverRecord record = require(id);
        if (record.status() != SwitchoverStatus.PENDING) {
            throw ApiException.conflict("只有待确认（PENDING）的切换可以开始，当前 " + record.status());
        }
        SwitchoverRecord starting = record.copy(SwitchoverStatus.STARTING_NEW, null, null, null, null,
                "已确认：正在启动新版本 v" + record.taskVersion() + "（旧作业继续运行）");
        repository.update(starting);
        auditLogRepository.record("SWITCHOVER_CONFIRM", "task", record.taskId(),
                "switchover=" + id + ",previousRun=" + record.previousRunId());
        return view(advance(starting));
    }

    /**
     * 取消切换：把新作业停掉，**旧作业继续跑**（取消不等于放弃同步）。
     *
     * <p>`DRAINING_OLD` 之后拒绝取消：那时旧作业已经在停，再取消会把两个作业都停掉。
     */
    public SwitchoverView cancel(String id) {
        SwitchoverRecord record = require(id);
        if (record.status().terminal()) {
            throw ApiException.conflict("切换已结束（" + record.status() + "），无需取消");
        }
        if (record.status().oldStopping()) {
            throw ApiException.conflict(
                    "旧作业已经在停止中，此时取消会让两个作业都停下（等于断流）；"
                            + "请等待切换完成后，如需回退再重新提交旧版本");
        }
        if (record.status() == SwitchoverStatus.PENDING) {
            // 还没启动任何作业，取消是纯记录操作
            SwitchoverRecord aborted = record.finish(SwitchoverStatus.ABORTED,
                    "已取消（未启动新作业，旧作业一直在同步）");
            repository.update(aborted);
            auditLogRepository.record("SWITCHOVER_CANCEL", "task", record.taskId(),
                    "switchover=" + id + ",phase=PENDING");
            return view(aborted);
        }
        SwitchoverRecord requested = record.copy(null, null, null, null, true,
                "已请求取消：正在停止新作业，旧作业继续同步");
        repository.update(requested);
        auditLogRepository.record("SWITCHOVER_CANCEL", "task", record.taskId(),
                "switchover=" + id + ",phase=" + record.status());
        return view(advance(requested));
    }

    public SwitchoverView get(String id) {
        return view(require(id));
    }

    public List<SwitchoverView> listByTask(String taskId) {
        return repository.findByTask(taskId).stream().map(this::view).toList();
    }

    // ------------------------------------------------------------------ 推进

    /**
     * 推进所有未结束的切换，返回状态发生变化（或要停作业）的条数。
     *
     * <p>单条失败不中断整轮：一条坏数据不该让其它任务的切换停摆。
     */
    public int tick() {
        int changed = 0;
        for (SwitchoverRecord record : repository.findActiveAll()) {
            try {
                SwitchoverRecord before = record;
                SwitchoverRecord after = advance(record);
                if (after.status() != before.status()
                        || !java.util.Objects.equals(after.newRunId(), before.newRunId())) {
                    changed++;
                }
            } catch (RuntimeException e) {
                log.warn("切换推进失败 id={} status={}: {}", record.id(), record.status(), e.getMessage());
            }
        }
        return changed;
    }

    /** 连续推进「不需要等外部系统」的转移；每步幂等且状态已落库，设上限防死循环。 */
    SwitchoverRecord advance(SwitchoverRecord record) {
        SwitchoverRecord current = record;
        for (int step = 0; step < 5; step++) {
            SwitchoverRecord next = advanceOnce(current);
            if (next.status() == current.status()
                    && java.util.Objects.equals(next.newRunId(), current.newRunId())) {
                return next;
            }
            current = next;
            if (current.status().terminal()) {
                return current;
            }
        }
        return current;
    }

    private SwitchoverRecord advanceOnce(SwitchoverRecord record) {
        return switch (record.status()) {
            case PENDING -> record;
            case STARTING_NEW -> record.cancelRequested() ? cancelNewRun(record) : checkNew(record);
            case RUNNING_BOTH -> record.cancelRequested() ? cancelNewRun(record) : checkBoth(record);
            case DRAINING_OLD -> checkDraining(record);
            default -> record;
        };
    }

    /** STARTING_NEW：先把新作业启动起来（只启动一次），再看它的状态。 */
    private SwitchoverRecord checkNew(SwitchoverRecord record) {
        SwitchoverRecord current = record;
        if (current.newRunId() == null) {
            current = startNew(current);
            if (current.status().terminal()) {
                return current;
            }
        }
        RunRecord newRun = runOf(current.newRunId());
        if (newRun == null) {
            return current.copy(null, null, null, null, null,
                    "新作业记录暂不可见（run=" + current.newRunId() + "），等待下一轮");
        }
        if (newRun.status() == RunStatus.RUNNING) {
            Instant settleUntil = Instant.now().plusSeconds(current.settleSeconds());
            SwitchoverRecord updated = current.copy(SwitchoverStatus.RUNNING_BOTH, null, settleUntil, null, null,
                    "两个作业同时在跑（旧 run=" + current.previousRunId() + "，新 run=" + newRun.id()
                            + "）；新版本稳定到 " + settleUntil + " 后停止旧作业");
            repository.update(updated);
            auditLogRepository.record("SWITCHOVER_BOTH_RUNNING", "task", current.taskId(),
                    "switchover=" + current.id() + ",oldRun=" + current.previousRunId()
                            + ",newRun=" + newRun.id());
            return updated;
        }
        if (newRun.status().terminal()) {
            return abort(current, "新作业已结束（" + newRun.status() + "："
                    + safe(newRun.message()) + "）；**旧作业未受影响，仍在同步**，可修复后重新发起切换");
        }
        return current.copy(null, null, null, null, null,
                "新作业状态 " + newRun.status() + "，等待其开始运行（旧作业继续同步）");
    }

    /** 启动新版本；失败即中止切换（旧作业仍然在跑）。 */
    private SwitchoverRecord startNew(SwitchoverRecord record) {
        try {
            var run = runService.launchForSwitchover(record.taskId(), record.id());
            SwitchoverRecord updated = record.copy(null, run.id(), null, null, null,
                    "已启动新版本 v" + record.taskVersion() + "（run=" + run.id() + "，状态 "
                            + run.status() + "）；旧作业继续运行");
            repository.update(updated);
            auditLogRepository.record("SWITCHOVER_START_NEW", "task", record.taskId(),
                    "switchover=" + record.id() + ",newRun=" + run.id()
                            + ",version=" + record.taskVersion());
            return updated;
        } catch (RuntimeException e) {
            return abort(record, "新版本提交失败：" + safe(e.getMessage())
                    + "；**旧作业未受影响，仍在同步**，修复后可重新发起切换");
        }
    }

    /** RUNNING_BOTH：守住三件事——旧作业还活着、新作业还活着、settle 到点才停旧的。 */
    private SwitchoverRecord checkBoth(SwitchoverRecord record) {
        RunRecord oldRun = runOf(record.previousRunId());
        RunRecord newRun = runOf(record.newRunId());
        if (oldRun == null || oldRun.status().terminal()) {
            return succeed(record, "旧作业已结束（" + statusOf(oldRun) + "），新作业接管；切换完成");
        }
        if (newRun == null || newRun.status().terminal()) {
            return abort(record, "新作业已结束（" + statusOf(newRun) + "：" + safe(statusMessage(newRun))
                    + "）；**旧作业继续同步，未受影响**，可修复后重新发起切换");
        }
        Instant now = Instant.now();
        if (record.settleUntil() != null && now.isBefore(record.settleUntil())) {
            return record;
        }
        try {
            var stopping = runService.stop(record.previousRunId());
            Instant deadline = now.plusSeconds(properties.oldStopTimeout());
            SwitchoverRecord updated = record.copy(SwitchoverStatus.DRAINING_OLD, null, null, deadline, null,
                    "已请求优雅停止旧作业（run=" + record.previousRunId() + "，状态 " + stopping.status()
                            + "）；新作业已在运行，等待旧作业收敛");
            repository.update(updated);
            auditLogRepository.record("SWITCHOVER_DRAIN_OLD", "task", record.taskId(),
                    "switchover=" + record.id() + ",oldRun=" + record.previousRunId()
                            + ",savepoint=" + safe(stopping.savepointPath()));
            return updated;
        } catch (RuntimeException e) {
            // 可能只是"刚好已经停了"的竞态：先复查再判失败，避免误报
            RunRecord reread = runOf(record.previousRunId());
            if (reread == null || reread.status().terminal()) {
                return succeed(record, "旧作业已结束（" + statusOf(reread) + "），新作业接管；切换完成");
            }
            return fail(record, "停止旧作业失败：" + safe(e.getMessage())
                    + "；两个作业同时在跑，请人工确认（旧 run=" + record.previousRunId() + "）");
        }
    }

    /** DRAINING_OLD：等旧作业收敛；超时则判定失败（两个都在写，必须人工）。 */
    private SwitchoverRecord checkDraining(SwitchoverRecord record) {
        RunRecord oldRun = runOf(record.previousRunId());
        if (oldRun == null || oldRun.status().terminal()) {
            return succeed(record, "旧作业已停止（" + statusOf(oldRun) + "），新作业接管；切换完成");
        }
        Instant now = Instant.now();
        if (record.oldStopDeadline() != null && now.isAfter(record.oldStopDeadline())) {
            return fail(record, "旧作业在 " + properties.oldStopTimeout() + " 秒内未停止（当前 "
                    + oldRun.status() + "）：两个作业可能同时写同一张表，请人工处理（旧 run="
                    + oldRun.id() + "）");
        }
        return record;
    }

    /** 取消进行中的新作业（旧作业不受影响）。 */
    private SwitchoverRecord cancelNewRun(SwitchoverRecord record) {
        RunRecord newRun = runOf(record.newRunId());
        if (newRun == null || newRun.status().terminal()) {
            return abort(record, "已取消切换：新作业未在运行（" + statusOf(newRun) + "），**旧作业继续同步**");
        }
        if (newRun.status() == RunStatus.STOPPING) {
            return record.copy(null, null, null, null, null,
                    "已请求取消新作业（状态 " + newRun.status() + "），等待其停止；旧作业继续同步");
        }
        try {
            runService.cancel(newRun.id());
            return record.copy(null, null, null, null, null,
                    "已请求取消新作业（run=" + newRun.id() + "），等待其停止；旧作业继续同步");
        } catch (RuntimeException e) {
            return record.copy(null, null, null, null, null,
                    "取消新作业失败：" + safe(e.getMessage()) + "；将重试（旧作业继续同步）");
        }
    }

    // ------------------------------------------------------------------ 终态

    private SwitchoverRecord succeed(SwitchoverRecord record, String message) {
        clearMarker(record);
        SwitchoverRecord done = record.finish(SwitchoverStatus.SUCCEEDED, message);
        repository.update(done);
        auditLogRepository.record("SWITCHOVER_DONE", "task", record.taskId(),
                "switchover=" + record.id() + ",newRun=" + record.newRunId()
                        + ",version=" + record.taskVersion());
        log.info("切换完成 task={} id={} newRun={}", record.taskId(), record.id(), record.newRunId());
        return done;
    }

    private SwitchoverRecord abort(SwitchoverRecord record, String message) {
        clearMarker(record);
        SwitchoverRecord done = record.finish(SwitchoverStatus.ABORTED, message);
        repository.update(done);
        auditLogRepository.record("SWITCHOVER_ABORT", "task", record.taskId(),
                "switchover=" + record.id() + ",at=" + record.status() + ",newRun=" + record.newRunId());
        log.warn("切换中止 task={} id={}: {}", record.taskId(), record.id(), message);
        return done;
    }

    private SwitchoverRecord fail(SwitchoverRecord record, String message) {
        SwitchoverRecord done = record.finish(SwitchoverStatus.FAILED, message);
        repository.update(done);
        auditLogRepository.record("SWITCHOVER_FAILED", "task", record.taskId(),
                "switchover=" + record.id() + ",oldRun=" + record.previousRunId()
                        + ",newRun=" + record.newRunId());
        log.error("切换失败 task={} id={}: {}", record.taskId(), record.id(), message);
        return done;
    }

    /**
     * 清除新 run 的切换标记，恢复「每任务一个活跃 run」的原有不变量。
     *
     * <p>只在「另一个作业已是终态」时调用（SUCCEEDED / ABORTED），否则会撞唯一索引——
     * 那是数据库在提醒我们：此刻确实还有两个作业在跑（FAILED 分支），不能清。
     */
    private void clearMarker(SwitchoverRecord record) {
        try {
            runRepository.clearSwitchoverMarker(record.id());
        } catch (RuntimeException e) {
            log.warn("清除切换标记失败 id={}: {}", record.id(), e.getMessage());
        }
    }

    // ------------------------------------------------------------------ 工具

    private SwitchoverRecord require(String id) {
        return repository.findById(id)
                .orElseThrow(() -> ApiException.notFound("切换不存在: " + id));
    }

    private SwitchoverView view(SwitchoverRecord record) {
        return new SwitchoverView(
                record.id(), record.taskId(), record.taskVersion(), record.previousRunId(),
                record.newRunId(), record.status(), record.settleSeconds(), record.settleUntil(),
                record.message(), record.createdAt(), record.updatedAt(), record.finishedAt(),
                record.status().active());
    }

    private RunRecord runOf(String runId) {
        if (runId == null || runId.isBlank()) {
            return null;
        }
        return runRepository.findById(runId).orElse(null);
    }

    private static String statusOf(RunRecord run) {
        return run == null ? "记录已不存在" : run.status().name();
    }

    private static String statusMessage(RunRecord run) {
        return run == null ? "" : run.message();
    }

    private static String safe(String value) {
        return value == null || value.isBlank() ? "-" : value;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /** 创建切换的请求（settle 窗口可覆盖默认值，便于小表快切、大表慢切）。 */
    public record CreateSwitchoverRequest(Integer settleSeconds) {
    }
}
