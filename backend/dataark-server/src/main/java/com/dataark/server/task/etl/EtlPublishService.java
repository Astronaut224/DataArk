package com.dataark.server.task.etl;

import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.audit.AuditLogRepository;
import com.dataark.server.task.TaskRecord;
import com.dataark.server.task.TaskService;
import com.dataark.server.task.TaskVersionRecord;
import com.dataark.server.task.spec.TaskSpecDocument;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * ETL 规则发布（GL7 §6.3）：把"改了规则"这件事从"悄悄生效"变成**显式决策**。
 *
 * <p>为什么必须做成独立动作：{@code PUT /tasks/{id}} 只是存了一个新版本，
 * 但用户真正要回答的是「存量数据怎么办」。四种策略（仅增量 / 范围重算 / 全量重算 / 暂不发布）
 * 的后果完全不同——尤其"仅增量生效"会让目标端长期存在两种口径，必须在界面上常驻提示，
 * 直到用户完成全量重算或明确接受。
 *
 * <p>**不做的事**（§6.3.3）：不声称"某时间点前的数据是 vN 口径"。
 * 旧记录在新规则发布后一旦 UPDATE 就会按新规则重加工，按时间推断行级版本是错的；
 * 这里只记录"整任务级"的近似状态，并在文案里写明是近似。
 */
@Service
public class EtlPublishService {

    private static final Logger log = LoggerFactory.getLogger(EtlPublishService.class);

    private final TaskService taskService;
    private final EtlPublishRepository repository;
    private final EtlImpactService impactService;
    private final AuditLogRepository auditLogRepository;

    public EtlPublishService(TaskService taskService, EtlPublishRepository repository,
                             EtlImpactService impactService,
                             AuditLogRepository auditLogRepository) {
        this.taskService = taskService;
        this.repository = repository;
        this.impactService = impactService;
        this.auditLogRepository = auditLogRepository;
    }

    /**
     * 发布请求。
     *
     * @param strategy        存量处理策略（必填）
     * @param acknowledgeHighRisk 是否已接受高风险变更（filter/主键/sequence/删除语义）
     * @param rangeColumn     范围重算的列（RANGE_RECOMPUTE 必填）
     * @param rangeStart/rangeEnd 范围边界（与补数同一套 Key/Time 模式）
     * @param note            备注（审计用）
     */
    public record PublishRequest(EtlPublishRecord.Strategy strategy, Boolean acknowledgeHighRisk,
                                 String rangeColumn, String rangeStart, String rangeEnd,
                                 String note) {
        public PublishRequest {
            // 默认 HOLD：不传策略等价于"暂不发布"，绝不默认采用会改数据的策略
            if (strategy == null) {
                strategy = EtlPublishRecord.Strategy.HOLD;
            }
        }
    }

    /**
     * 发布结果视图。
     *
     * @param changes    本次变更清单（人话）
     * @param mixed      任务当前是否处于混合口径
     * @param mixedReason 混合口径的原因（必须是近似描述，不能是行级断言）
     * @param estimate   重算类策略的资源评估（行数/预计影响），未做评估时为 null
     */
    public record PublishView(EtlPublishRecord record, List<EtlChangeClassifier.Change> changes,
                              boolean mixed, String mixedReason, String estimate) {
    }

    /** 当前状态视图（任务详情页常驻提示用）。 */
    public record StateView(boolean mixed, Integer sinceVersion, Instant sinceAt, String reason,
                            String limitation) {
    }

    @Transactional
    public PublishView publish(String taskId, PublishRequest request, String actor) {
        TaskRecord task = taskService.require(taskId);
        int currentVersion = task.currentVersion();
        TaskSpecDocument current = taskService.documentOfVersion(taskId, currentVersion);

        TaskSpecDocument previous = null;
        String previousSequence = null;
        if (currentVersion > 1) {
            try {
                previous = taskService.documentOfVersion(taskId, currentVersion - 1);
                previousSequence = previous.sequenceColumn();
            } catch (RuntimeException e) {
                // 上一版读不到（历史清理）：不阻断发布，但要让 diff 变成"无法比较"
                log.info("发布时读不到上一版本（task={} v{}）：{}", taskId, currentVersion - 1,
                        e.getMessage());
            }
        }
        // sequence 列存在**版本快照**里（不是任务头部），所以直接读该版本文档
        String currentSequence = current.sequenceColumn();

        EtlChangeClassifier.Diff diff =
                EtlChangeClassifier.classify(previous, current, previousSequence, currentSequence);

        if (diff.hasHighRisk() && !Boolean.TRUE.equals(request.acknowledgeHighRisk())) {
            throw ApiException.badRequest("本次变更含高风险项（过滤条件 / sequence 等），"
                    + "会改变目标端哪些行存在或并发保护语义。请逐项确认后传 acknowledgeHighRisk=true："
                    + diff.changes().stream()
                            .filter(change -> change.severity() == EtlChangeClassifier.Severity.HIGH)
                            .map(EtlChangeClassifier.Change::detail)
                            .reduce((left, right) -> left + "；" + right).orElse(""));
        }

        EtlPublishRecord.Strategy strategy = request.strategy();
        if (strategy == EtlPublishRecord.Strategy.RANGE_RECOMPUTE
                && (isBlank(request.rangeColumn()) || isBlank(request.rangeStart())
                    || isBlank(request.rangeEnd()))) {
            throw ApiException.badRequest("指定范围重算必须给出 rangeColumn / rangeStart / rangeEnd"
                    + "（范围外仍是旧口径，这一点会在报告里标明）");
        }

        // 资源评估：全量重算**必须**做（§6.3.1）；过滤条件变化时也做——
        // 那是"会删掉多少个目标行"的唯一具体数字，比任何文字警告都管用。
        boolean filterTouched = diff.changes().stream()
                .anyMatch(change -> change.kind().startsWith("FILTER_"));
        String estimate = null;
        if (strategy == EtlPublishRecord.Strategy.FULL_RECOMPUTE || filterTouched) {
            estimate = estimateOf(taskId, current);
        }

        Instant now = Instant.now();
        EtlPublishRecord record = new EtlPublishRecord(
                "pub_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                taskId, currentVersion, strategy,
                blankToNull(request.rangeColumn()), blankToNull(request.rangeStart()),
                blankToNull(request.rangeEnd()),
                diff.summary() + (diff.changes().isEmpty() ? "" : "：" + describe(diff)),
                diff.hasHighRisk() ? "HIGH" : "NONE",
                Boolean.TRUE.equals(request.acknowledgeHighRisk()),
                strategy.mixedRules(), null, blankToNull(request.note()), actor, now);
        repository.insert(record);

        // 混合口径标记：只有"会让两种口径共存"的策略才置位；全量重算视为清除
        EtlPublishRepository.MixedState state;
        if (strategy.mixedRules()) {
            state = new EtlPublishRepository.MixedState(true, currentVersion, now,
                    "按「" + strategyLabel(strategy) + "」发布了 v" + currentVersion
                            + "：目标端同时存在旧口径与新口径加工的数据（整任务级近似判断，"
                            + "不是逐行结论——旧记录在新规则发布后一旦 UPDATE 会按新规则重加工）");
        } else if (strategy == EtlPublishRecord.Strategy.FULL_RECOMPUTE) {
            state = EtlPublishRepository.MixedState.NONE;
        } else {
            // HOLD：不改运行口径，保持既有状态
            state = repository.findState(taskId).orElse(EtlPublishRepository.MixedState.NONE);
        }
        repository.saveState(taskId, state, now);

        auditLogRepository.record("ETL_PUBLISH", "task", taskId,
                "version=" + currentVersion + ",strategy=" + strategy.name()
                        + ",risk=" + record.riskLevel() + ",mixed=" + state.mixed()
                        + (estimate == null ? "" : ",estimate=" + estimate));

        return new PublishView(record, diff.changes(), state.mixed(), state.reason(), estimate);
    }

    /**
     * 发布**预览**：只算变更与风险，不落任何记录（向导的第一步）。
     *
     * <p>为什么要它：用户必须"先看到改了什么、风险在哪"，再决定存量策略。
     * 若只有 publish，用户就得先按下按钮才知道后果——这正是要避免的。
     */
    public PublishView preview(String taskId) {
        TaskRecord task = taskService.require(taskId);
        int currentVersion = task.currentVersion();
        TaskSpecDocument current = taskService.documentOfVersion(taskId, currentVersion);
        TaskSpecDocument previous = null;
        String previousSequence = null;
        if (currentVersion > 1) {
            try {
                previous = taskService.documentOfVersion(taskId, currentVersion - 1);
                previousSequence = previous.sequenceColumn();
            } catch (RuntimeException e) {
                log.info("预览时读不到上一版本（task={} v{}）：{}", taskId, currentVersion - 1,
                        e.getMessage());
            }
        }
        EtlChangeClassifier.Diff diff = EtlChangeClassifier.classify(
                previous, current, previousSequence, current.sequenceColumn());

        boolean filterTouched = diff.changes().stream()
                .anyMatch(change -> change.kind().startsWith("FILTER_"));
        String estimate = filterTouched ? estimateOf(taskId, current) : null;

        EtlPublishRepository.MixedState state =
                repository.findState(taskId).orElse(EtlPublishRepository.MixedState.NONE);
        // 预览不产生记录：record 只用于承载"这是哪一版"，id/decidedAt 明确标成未发布
        EtlPublishRecord pending = new EtlPublishRecord(
                "preview", taskId, currentVersion, EtlPublishRecord.Strategy.HOLD,
                null, null, null, diff.summary(), diff.hasHighRisk() ? "HIGH" : "NONE",
                false, state.mixed(), null, null, null, Instant.now());
        return new PublishView(pending, diff.changes(), state.mixed(), state.reason(), estimate);
    }

    /** 任务当前状态（详情页常驻提示）。 */
    public StateView state(String taskId) {
        taskService.require(taskId);
        EtlPublishRepository.MixedState state =
                repository.findState(taskId).orElse(EtlPublishRepository.MixedState.NONE);
        return new StateView(state.mixed(), state.sinceVersion(), state.sinceAt(), state.reason(),
                "混合口径是**整任务级近似**描述：平台不按时间/记录推断单行属于哪一版口径；"
                        + "需要行级版本只能靠目标表上的显式版本列（业务自行设计，平台不强制）。");
    }

    public List<EtlPublishRecord> history(String taskId) {
        taskService.require(taskId);
        return repository.findByTask(taskId);
    }

    /** 全量重算的资源评估：直接复用影响预览的只读计数。 */
    private String estimateOf(String taskId, TaskSpecDocument document) {
        StringBuilder text = new StringBuilder();
        for (var route : document.routes()) {
            if (route.etl() == null || route.etl().isEmpty()) {
                continue;
            }
            try {
                EtlImpactService.ImpactView view =
                        impactService.preview(taskId, route.sourceTable(), route.etl(), document);
                text.append(route.sourceTable()).append("：源 ").append(view.sourceRows())
                        .append(" 行、目标 ").append(view.sinkRows())
                        .append(" 行、预计删 ").append(view.estimatedDeleted()).append("；");
            } catch (RuntimeException e) {
                text.append(route.sourceTable()).append("：评估失败（").append(e.getMessage()).append("）；");
            }
        }
        return text.isEmpty() ? null : text.toString();
    }

    private static String describe(EtlChangeClassifier.Diff diff) {
        return diff.changes().stream().map(EtlChangeClassifier.Change::detail)
                .reduce((left, right) -> left + "；" + right).orElse("");
    }

    static String strategyLabel(EtlPublishRecord.Strategy strategy) {
        return switch (strategy) {
            case INCREMENTAL_ONLY -> "仅增量生效";
            case RANGE_RECOMPUTE -> "指定范围重算";
            case FULL_RECOMPUTE -> "全量重算";
            case HOLD -> "暂不发布";
        };
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
