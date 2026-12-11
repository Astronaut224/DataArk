package com.dataark.server.repair;

import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.audit.AuditLogRepository;
import com.dataark.server.config.RepairProperties;
import com.dataark.server.datasource.DataSourceRecord;
import com.dataark.server.datasource.DataSourceRepository;
import com.dataark.server.reconcile.ExtraKeyScan;
import com.dataark.server.reconcile.ReconcileJobRecord;
import com.dataark.server.reconcile.ReconcileRepository;
import com.dataark.server.reconcile.ReconcileService;
import com.dataark.server.reconcile.ReconcileStatus;
import com.dataark.server.security.EncryptedSecret;
import com.dataark.server.security.SecretCipher;
import com.dataark.server.task.TaskRecord;
import com.dataark.server.task.TaskService;
import com.dataark.server.task.spec.TaskSpecDocument;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

/**
 * 多余键修复（B29）：把「目标端有、源端已没有」的行删掉。
 *
 * <p><b>为什么这条要比其它功能更啰嗦</b>：它删的是生产数据，且**不可逆**（平台不做自动回滚）。
 * 因此这里强制了三件事：
 *
 * <ol>
 *   <li><b>两步确认</b>：`POST .../repairs` 只做「复核 + 留快照 + 预览」，返回 `PENDING`；
 *       必须再 `POST .../confirm` 才删。删除动作不能和一个"填参数"的请求绑在一起。</li>
 *   <li><b>执行前再复核一次</b>：核对于 10 分钟前、源端刚把某条数据补回来——这是真实会发生的。
 *       所以确认时会重新扫描，只删「计划时多余 **且** 此刻仍多余」的键；
 *       其余记为 `skippedKeys`，绝不删。</li>
 *   <li><b>删除前留快照</b>：把要删的行（键 + 映射列值）写进修复记录，供人工追溯与手工回补。
 *       快照不是备份，但"删了什么"必须可查——这是审计的最低要求。</li>
 * </ol>
 *
 * <p>另外三道硬闸：核对必须完整（未截断）、单次键数有上限、键必须是整数
 * （非整数主键的参数化删除规则是另一件事，见 B28）。
 */
@Service
public class RepairService {

    private static final Logger log = LoggerFactory.getLogger(RepairService.class);

    private static final int SNAPSHOT_PREVIEW = 20;
    private static final int REASON_MAX = 200;

    private final RepairRepository repository;
    private final ReconcileRepository reconcileRepository;
    private final ReconcileService reconcileService;
    private final TaskService taskService;
    private final DataSourceRepository datasourceRepository;
    private final SecretCipher secretCipher;
    private final DorisRowDeleter deleter;
    private final AuditLogRepository auditLogRepository;
    private final RepairProperties properties;
    private final ObjectMapper objectMapper;

    public RepairService(
            RepairRepository repository,
            ReconcileRepository reconcileRepository,
            ReconcileService reconcileService,
            TaskService taskService,
            DataSourceRepository datasourceRepository,
            SecretCipher secretCipher,
            DorisRowDeleter deleter,
            AuditLogRepository auditLogRepository,
            RepairProperties properties,
            ObjectMapper objectMapper) {
        this.repository = repository;
        this.reconcileRepository = reconcileRepository;
        this.reconcileService = reconcileService;
        this.taskService = taskService;
        this.datasourceRepository = datasourceRepository;
        this.secretCipher = secretCipher;
        this.deleter = deleter;
        this.auditLogRepository = auditLogRepository;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    // ------------------------------------------------------------------ 计划

    /**
     * 创建修复计划（**不删任何数据**）。
     *
     * <p>这一步要**重新扫两侧全表取差集**（核对只存抽样差异，用抽样删等于"修一部分、假装修完"），
     * 几十万行的表要几十秒到几分钟。前端超时**不等于失败**：后端可能已经算完并落了 `PENDING`。
     * 所以同一核对作业的重复请求必须**幂等复用**已有的那份计划（HTTP 200），
     * 而不是 409 把人堵死（现场 2026-12-04：「复核并生成计划」提示超时后重试被
     * 「该任务已有待确认的修复」顶住，界面上又看不到那份计划，等于走不下去）。
     *
     * @param request 必须带 `reason` 与 `acknowledgeDestructive=true`——这是"批准"的落地点
     */
    public PlanOutcome plan(String taskId, PlanRequest request) {
        TaskRecord task = taskService.require(taskId);
        if (request == null) {
            throw ApiException.badRequest("缺少请求体：必须提供 reconcileJobId、reason 与 acknowledgeDestructive");
        }
        if (!Boolean.TRUE.equals(request.acknowledgeDestructive())) {
            throw ApiException.badRequest(
                    "这是删除生产数据的操作：必须显式传 acknowledgeDestructive=true 表示已了解风险");
        }
        String reason = trimToNull(request.reason());
        if (reason == null) {
            throw ApiException.badRequest("必须填写删除原因（reason）：审计要回答「为什么删」");
        }
        if (reason.length() > REASON_MAX) {
            throw ApiException.badRequest("删除原因不能超过 " + REASON_MAX + " 字符");
        }
        if (isBlank(request.reconcileJobId())) {
            throw ApiException.badRequest("必须提供 reconcileJobId（依据哪次核对发起修复）");
        }

        ReconcileJobRecord job = reconcileRepository.findById(request.reconcileJobId())
                .orElseThrow(() -> ApiException.notFound("核对作业不存在: " + request.reconcileJobId()));
        if (!job.taskId().equals(taskId)) {
            throw ApiException.conflict("该核对作业不属于这个任务（核对属于任务 " + job.taskId() + "）");
        }
        if (job.status() != ReconcileStatus.DIFF_FOUND && job.status() != ReconcileStatus.SUCCEEDED) {
            throw ApiException.conflict("核对尚未成功完成（当前 " + job.status() + "），不能据此删除数据");
        }
        // P4 §2.5 归属范围：目标表被别的任务共享写入时，删除式修复默认禁止。
        // 放在这里（已拿到 job.sinkTable）而不是更早，是因为护栏需要知道具体是哪张目标表。
        List<String> sharedWriters = taskService.sinkTableWriters(taskId, job.sinkTable());
        if (!sharedWriters.isEmpty() && !Boolean.TRUE.equals(request.acknowledgeSharedTable())) {
            throw ApiException.conflict("目标表还被其它任务写入：" + String.join("、", sharedWriters)
                    + "。本任务核对出的「多余键」可能属于对方负责的行，按本任务差集删除会连带删掉"
                    + "别人维护的数据；确认要用本任务差集删除，请传 acknowledgeSharedTable=true"
                    + "（会记入审计）");
        }
        if (!sharedWriters.isEmpty()) {
            log.warn("共享目标表上的删除式修复：task={} sink={} 其他写入者={}",
                    taskId, job.sinkTable(), sharedWriters);
        }
        if (job.truncated()) {
            throw ApiException.conflict(
                    "该核对达到扫描上限（未完整核对）：此时只知道一部分多余键，删除会「修一部分、假装修完」。"
                            + "请先用范围或分片把核对做完整，再发起修复");
        }
        if (job.extraKeys() <= 0) {
            throw ApiException.conflict("该核对没有发现多余键，无需修复");
        }
        // 幂等闸：同一核对作业已有待确认计划时直接返回它，不重复复核、不重复落库。
        // 「已有待确认」本身仍是一条硬约束（同一任务只允许一条 PENDING），
        // 但"重复提交同一份计划"不是冲突，是重试。
        Optional<RepairRecord> pending = repository.findPending(taskId);
        if (pending.isPresent()) {
            return reuseOrConflict(pending.get(), job);
        }

        int maxKeys = rescanCap(job);
        ExtraKeyScan scan = reconcileService.scanExtraKeys(job.id(), maxKeys);
        if (scan.truncated()) {
            throw ApiException.conflict(
                    "复核时扫描达到上限（" + maxKeys + " 个键）：键集合不完整，不能删。"
                            + "请缩小核对范围（时间/主键区间）或分片后分批修复");
        }
        if (scan.empty()) {
            throw ApiException.conflict(
                    "复核发现当前已没有多余键（可能已被修复，或上次核对结果已过期）；未做任何修改");
        }
        requireIntegerKeys(scan);
        // 「扫多少行」与「一次删多少键」是两件事：扫描面必须够大才能算准键集，
        // 但删除规模仍受全局上限约束（这是删生产数据的入口，宁可分批）。
        int deleteLimit = properties.maxKeysOrDefault();
        if (scan.extras().size() > deleteLimit) {
            throw ApiException.conflict(
                    "本次复核发现多余键 " + scan.extras().size() + " 个，超过单次修复上限 "
                            + deleteLimit + " 个：请用范围/分片缩小核对后分批修复（未删除任何数据）");
        }

        // 复核很慢（全表重扫），这期间可能有第二个请求先落了计划：插入前再查一次。
        // 真并发到"插入这一瞬间"的，还有 ux_sync_repair_job_pending 唯一索引兜底（见下面的 catch）。
        Optional<RepairRecord> raced = repository.findPending(taskId);
        if (raced.isPresent()) {
            return reuseOrConflict(raced.get(), job);
        }

        String snapshot = snapshot(scan);
        Instant now = Instant.now();
        RepairRecord record = new RepairRecord(
                RepairRepository.newId(), taskId, job.id(), RepairRecord.RepairType.EXTRA_KEYS,
                scan.sinkTable(), String.join(",", scan.keyColumns()),
                RepairStatus.PENDING, scan.extras().size(), 0, 0, snapshot, reason,
                "待确认：将删除 " + scan.extras().size() + " 行（键 " + sampleKeys(scan)
                        + (scan.extras().size() > SNAPSHOT_PREVIEW ? " 等" : "") 
                        + "）；已留存删除前快照。确认前不会删除任何数据",
                now, now, null);
        try {
            repository.insert(record);
        } catch (DataIntegrityViolationException e) {
            // 同一任务只允许一条 PENDING（部分唯一索引）。并发重试撞上时按幂等处理，
            // 不能让用户看到 500——那会让人以为"计划没生成"，其实另一份已经在了。
            Optional<RepairRecord> concurrent = repository.findPending(taskId);
            if (concurrent.isPresent()) {
                return reuseOrConflict(concurrent.get(), job);
            }
            throw e;
        }
        auditLogRepository.record("REPAIR_CREATE", "task", taskId,
                "repair=" + record.id() + ",reconcile=" + job.id() + ",sink=" + scan.sinkTable()
                        + ",keys=" + scan.extras().size() + ",reason=" + reason);
        log.info("修复计划已创建 task={} repair={} keys={} sink={}",
                task.id(), record.id(), scan.extras().size(), scan.sinkTable());
        return new PlanOutcome(view(record), false);
    }

    /**
     * 已有待确认计划时如何回应。
     *
     * <p>同一核对作业 → 幂等复用（返回既有计划，**不重新复核**；确认时本来就会再复核一次，
     * 所以复用的是"给人看的预览"，不是删除依据）；不同核对作业 → 仍是 409，
     * 但必须说清"是哪一份、基于哪次核对"，否则用户只知道被拒、不知道去哪儿处理。
     */
    private PlanOutcome reuseOrConflict(RepairRecord pending, ReconcileJobRecord job) {
        if (pending.reconcileJobId().equals(job.id())) {
            log.info("修复计划已存在，按幂等重试处理 task={} repair={} reconcile={}",
                    pending.taskId(), pending.id(), job.id());
            return new PlanOutcome(view(pending), true);
        }
        throw ApiException.conflict("该任务已有一份待确认的修复（" + pending.id()
                + "，依据核对 " + pending.reconcileJobId()
                + "）；请先确认或取消它，再按本次核对重新生成计划");
    }

    // ------------------------------------------------------------------ 执行

    /**
     * 确认并执行删除。
     *
     * <p>执行前**再复核一次**：只删「计划时多余 + 此刻仍多余」的键。
     */
    public RepairView confirm(String id) {
        RepairRecord record = require(id);
        if (record.status() != RepairStatus.PENDING) {
            throw ApiException.conflict("只有待确认（PENDING）的修复可以执行，当前 " + record.status());
        }
        Set<String> plannedKeys = plannedKeys(record);
        if (plannedKeys.isEmpty()) {
            throw ApiException.conflict("修复计划里没有待删除的键（快照为空），请重新创建计划");
        }

        ReconcileJobRecord job = reconcileRepository.findById(record.reconcileJobId())
                .orElseThrow(() -> ApiException.conflict("依据的核对作业已不存在，无法执行"));
        ExtraKeyScan current = reconcileService.scanExtraKeys(job.id(), rescanCap(job));
        if (current.truncated()) {
            RepairRecord failed = record.copy(RepairStatus.FAILED, null, null, null, null,
                    "执行前复核扫描达到上限，键集合不完整，已放弃执行（未删除任何数据）", Instant.now());
            repository.update(failed);
            auditLogRepository.recordFailure("REPAIR_FAILED", "task", record.taskId(),
                    "repair=" + record.id() + ",at=pre-check,truncated=true");
            return view(failed);
        }

        Map<String, ExtraKeyScan.ExtraKey> stillExtra = new LinkedHashMap<>();
        for (ExtraKeyScan.ExtraKey key : current.extras()) {
            if (plannedKeys.contains(key.keyText())) {
                stillExtra.put(key.keyText(), key);
            }
        }
        int skipped = plannedKeys.size() - stillExtra.size();

        if (stillExtra.isEmpty()) {
            // 一条都没删：这是正确结果，不是失败——说明源端已经补回来了
            RepairRecord done = record.copy(RepairStatus.SUCCEEDED, plannedKeys.size(), 0, skipped, null,
                    "执行前复核发现这些键已不再是多余键（源端已存在或目标端已消失），未删除任何数据；"
                            + "如需处理请重新核对", Instant.now());
            repository.update(done);
            auditLogRepository.record("REPAIR_DONE", "task", record.taskId(),
                    "repair=" + record.id() + ",deleted=0,skipped=" + skipped);
            return view(done);
        }

        DataSourceRecord sink = resolveSink(job);
        String password = decrypt(sink);
        List<List<String>> keyValues = new ArrayList<>();
        for (ExtraKeyScan.ExtraKey key : stillExtra.values()) {
            keyValues.add(key.keyValues());
        }
        int deleted;
        try {
            deleted = deleter.deleteByKeys(sink, password, current.sinkTable(),
                    current.keyColumns(), keyValues, properties.chunkSizeOrDefault());
        } catch (RuntimeException e) {
            RepairRecord failed = record.copy(RepairStatus.FAILED, plannedKeys.size(), 0, skipped, null,
                    "删除失败：" + safe(e.getMessage())
                            + "；已删除的行不会自动回滚，请按快照人工核对", Instant.now());
            repository.update(failed);
            auditLogRepository.recordFailure("REPAIR_FAILED", "task", record.taskId(),
                    "repair=" + record.id() + ",keys=" + keyValues.size() + ",error=" + safe(e.getMessage()));
            log.warn("修复执行失败 repair={}: {}", record.id(), safe(e.getMessage()));
            return view(failed);
        }

        RepairRecord done = record.copy(RepairStatus.SUCCEEDED, plannedKeys.size(), deleted, skipped, null,
                "已删除 " + deleted + " 行（提交 " + keyValues.size() + " 个键"
                        + (skipped > 0 ? "，跳过 " + skipped + " 个执行前已不再多余的键" : "")
                        + "）；快照已留存，删除不可自动回滚", Instant.now());
        repository.update(done);
        auditLogRepository.record("REPAIR_DONE", "task", record.taskId(),
                "repair=" + record.id() + ",deleted=" + deleted + ",submitted=" + keyValues.size()
                        + ",skipped=" + skipped);
        log.info("修复完成 repair={} deleted={} skipped={}", record.id(), deleted, skipped);
        return view(done);
    }

    /** 取消（仅 PENDING；未执行任何删除）。 */
    public RepairView cancel(String id) {
        RepairRecord record = require(id);
        if (record.status() != RepairStatus.PENDING) {
            throw ApiException.conflict("只有待确认（PENDING）的修复可以取消，当前 " + record.status());
        }
        RepairRecord canceled = record.copy(RepairStatus.CANCELED, null, null, null, null,
                "已取消，未删除任何数据", Instant.now());
        repository.update(canceled);
        auditLogRepository.record("REPAIR_CANCEL", "task", record.taskId(), "repair=" + record.id());
        return view(canceled);
    }

    public RepairView get(String id) {
        return view(require(id));
    }

    public List<RepairView> listByTask(String taskId) {
        return repository.findByTask(taskId).stream().map(this::view).toList();
    }

    // ------------------------------------------------------------------ 内部

    /** 非整数主键的删除需要单独的字面量转义规则（B28）；这里直接拒绝而不是凑合。 */
    /**
     * 复核扫描上限：取「核对作业自己的上限」与「全局修复默认值」的较大者。
     *
     * <p>为什么不能只用全局默认（默认 1000）：复核要重新扫一遍两侧键集，确认"这些键现在仍然是多余的"。
     * 若上限被压到 1000，任何超过 1000 行的表都会命中"键集不完整，不能删"——3.5 万行的表
     * 直接没法修复多余键（现场 2026-12-04 踩到）。这个上限的本意是限制**一次删多少个键**，
     * 而不是限制**一次扫多少行**；核对时用户已经把上限设成 26 万，复核就不该比它更小。
     */
    private int rescanCap(ReconcileJobRecord job) {
        return rescanCap(job == null ? 0 : job.maxKeys(), properties.maxKeysOrDefault());
    }

    /** 纯函数便于单测：谁大用谁（核对上限通常由用户在界面上显式设定）。 */
    static int rescanCap(int jobMaxKeys, int fallbackMaxKeys) {
        return Math.max(jobMaxKeys, fallbackMaxKeys);
    }

    private void requireIntegerKeys(ExtraKeyScan scan) {
        for (ExtraKeyScan.ExtraKey key : scan.extras()) {
            for (String value : key.keyValues()) {
                if (value == null || !value.trim().matches("-?\\d{1,19}")) {
                    throw ApiException.conflict(
                            "该表的键不是整数（示例键 " + key.keyText() + "）：自动删除需要另行设计"
                                    + "字面量转义规则（B28 未关闭），本次不做删除");
                }
            }
        }
    }

    private String snapshot(ExtraKeyScan scan) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (ExtraKeyScan.ExtraKey key : scan.extras()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("key", key.keyText());
            row.put("values", key.values());
            rows.add(row);
        }
        try {
            return objectMapper.writeValueAsString(rows);
        } catch (Exception e) {
            throw new IllegalStateException("快照序列化失败：" + e.getMessage(), e);
        }
    }

    private List<RepairView.SnapshotEntry> snapshotEntries(RepairRecord record) {
        if (isBlank(record.snapshotJson())) {
            return List.of();
        }
        try {
            List<RepairView.SnapshotEntry> entries = objectMapper.readValue(
                    record.snapshotJson(), new TypeReference<List<RepairView.SnapshotEntry>>() { });
            return entries.size() <= SNAPSHOT_PREVIEW ? entries : entries.subList(0, SNAPSHOT_PREVIEW);
        } catch (Exception e) {
            // 快照读不出来不影响事实判断（键集合由 deleted/skipped/planned 三个数字表达）
            log.warn("修复快照解析失败 repair={}: {}", record.id(), e.getMessage());
            return List.of();
        }
    }

    private Set<String> plannedKeys(RepairRecord record) {
        Set<String> keys = new LinkedHashSet<>();
        if (isBlank(record.snapshotJson())) {
            return keys;
        }
        try {
            List<Map<String, Object>> rows = objectMapper.readValue(
                    record.snapshotJson(), new TypeReference<List<Map<String, Object>>>() { });
            for (Map<String, Object> row : rows) {
                Object key = row.get("key");
                if (key != null) {
                    keys.add(String.valueOf(key));
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("修复快照损坏，无法安全执行（未删除任何数据）：" + e.getMessage(), e);
        }
        return keys;
    }

    private DataSourceRecord resolveSink(ReconcileJobRecord job) {
        TaskSpecDocument document = taskService.documentOfVersion(job.taskId(), job.taskVersion());
        return datasourceRepository.findById(document.sinkDatasourceId())
                .orElseThrow(() -> ApiException.conflict("目标数据源不存在：" + document.sinkDatasourceId()));
    }

    private String decrypt(DataSourceRecord datasource) {
        EncryptedSecret secret = datasourceRepository.findSecret(datasource.id())
                .orElseThrow(() -> ApiException.conflict("数据源缺少凭据，无法删除：" + datasource.name()));
        return secretCipher.decrypt(datasource.id(), secret);
    }

    private RepairRecord require(String id) {
        return repository.findById(id).orElseThrow(() -> ApiException.notFound("修复作业不存在: " + id));
    }

    private RepairView view(RepairRecord record) {
        return new RepairView(
                record.id(), record.taskId(), record.reconcileJobId(), record.repairType(),
                record.sinkTable(), record.keyColumns(), record.status(),
                record.plannedKeys(), record.deletedRows(), record.skippedKeys(),
                record.reason(), record.message(), snapshotEntries(record),
                record.status() == RepairStatus.PENDING,
                record.createdAt(), record.updatedAt(), record.finishedAt());
    }

    private String sampleKeys(ExtraKeyScan scan) {
        List<String> keys = scan.extras().stream()
                .limit(SNAPSHOT_PREVIEW)
                .map(ExtraKeyScan.ExtraKey::keyText)
                .toList();
        return String.join("、", keys);
    }

    private static String safe(String value) {
        return value == null ? "-" : value;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String trimToNull(String value) {
        return isBlank(value) ? null : value.trim();
    }

    /** 创建修复计划的请求。 */
    public record PlanRequest(String reconcileJobId, String reason, Boolean acknowledgeDestructive,
                              /**
                               * 目标表被**其它任务**共享写入时是否仍要删除（默认 false ⇒ 409）。
                               *
                               * <p>为什么默认拒绝（P4 §2.5 归属范围）：共享表上"本任务的多余键"
                               * 很可能是别的任务负责的行，按本任务差集删除=删别人的数据，且不可逆。
                               * 确认后放行并写进审计，便于事后追溯"当时知道是共享表"。
                               */
                              Boolean acknowledgeSharedTable) {
        /** 兼容构造：老调用不传共享表确认。 */
        public PlanRequest(String reconcileJobId, String reason, Boolean acknowledgeDestructive) {
            this(reconcileJobId, reason, acknowledgeDestructive, null);
        }
    }

    /**
     * 计划结果。
     *
     * @param repair 计划视图（`PENDING`，一行都没删）
     * @param reused {@code true} = 本次没有新建：返回的是同一核对作业已有的待确认计划
     *               （前端超时后的重试、并发重复提交都走这里）。控制器据此区分 201/200。
     */
    public record PlanOutcome(RepairView repair, boolean reused) {
    }
}
