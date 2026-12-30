package com.dataark.server.task.flinksql;

import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.api.ErrorCodes;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Flink SQL 目标写入声明的唯一 owner。
 *
 * <p>声明由任务当前版本或任一活跃运行绑定的历史版本持有；保存/更新先确认声明，再落任务/版本；
 * 终态与删除时重算释放。历史多写入者冲突以 {@code task_id = NULL} 的占位行阻止新写入，
 * 不自动选赢家、不修改任务。
 */
@Service
public class FlinkSqlTargetClaimService {

    private static final Logger log = LoggerFactory.getLogger(FlinkSqlTargetClaimService.class);

    private final FlinkSqlTargetClaimRepository claimRepository;
    private final FlinkSqlTaskRepository taskRepository;
    private final FlinkSqlRunRepository runRepository;
    private final ObjectMapper objectMapper;

    public FlinkSqlTargetClaimService(FlinkSqlTargetClaimRepository claimRepository,
                                      FlinkSqlTaskRepository taskRepository,
                                      FlinkSqlRunRepository runRepository,
                                      ObjectMapper objectMapper) {
        this.claimRepository = claimRepository;
        this.taskRepository = taskRepository;
        this.runRepository = runRepository;
        this.objectMapper = objectMapper;
    }

    /**
     * 把任务的目标声明集合调整为 {@code desired}（目标 → 持有版本）。
     *
     * <p>先在事务内确认/写入新声明，再删除不再需要的旧声明；任一新声明冲突即整体失败，
     * 不产生部分任务、版本或声明。
     */
    @Transactional
    public void reconcileForTask(String taskId, Map<FlinkSqlTargetIdentity, Integer> desired) {
        Map<FlinkSqlTargetIdentity, FlinkSqlTargetClaim> existing = claimRepository.findByTask(taskId)
                .stream()
                .collect(Collectors.toMap(FlinkSqlTargetClaim::target, claim -> claim,
                        (first, second) -> first, LinkedHashMap::new));
        for (Map.Entry<FlinkSqlTargetIdentity, Integer> entry : desired.entrySet()) {
            FlinkSqlTargetIdentity target = entry.getKey();
            int version = Objects.requireNonNull(entry.getValue(), "目标声明版本不能为空");
            FlinkSqlTargetClaim current = existing.get(target);
            if (current == null) {
                Optional<FlinkSqlTargetClaim> occupied = claimRepository.findByTarget(target);
                if (occupied.isPresent()) {
                    throw conflict(target, occupied.get());
                }
                try {
                    claimRepository.insert(target, taskId, version);
                } catch (DataAccessException e) {
                    if (!isTargetUniqueViolation(e)) {
                        throw e;
                    }
                    Optional<FlinkSqlTargetClaim> winner = claimRepository.findByTarget(target);
                    if (winner.isPresent()) {
                        throw conflict(target, winner.get());
                    }
                    throw e;
                }
            } else if (!Objects.equals(current.taskVersion(), version)) {
                claimRepository.updateVersion(target, taskId, version);
            }
        }
        for (FlinkSqlTargetClaim current : existing.values()) {
            if (!desired.containsKey(current.target())) {
                claimRepository.delete(current.target(), taskId);
            }
        }
    }

    /** 启动前确认本任务仍持有目标声明；缺失时补建，属于他人/历史冲突则拒绝。 */
    @Transactional
    public void ensureClaimed(String taskId, FlinkSqlTargetIdentity target, int version) {
        Optional<FlinkSqlTargetClaim> existing = claimRepository.findByTarget(target);
        if (existing.isPresent()) {
            FlinkSqlTargetClaim claim = existing.get();
            if (!taskId.equals(claim.taskId())) {
                throw conflict(target, claim);
            }
            if (!Objects.equals(claim.taskVersion(), version)) {
                claimRepository.updateVersion(target, taskId, version);
            }
            return;
        }
        try {
            claimRepository.insert(target, taskId, version);
        } catch (DataAccessException e) {
            if (!isTargetUniqueViolation(e)) {
                throw e;
            }
            Optional<FlinkSqlTargetClaim> winner = claimRepository.findByTarget(target);
            if (winner.isPresent()) {
                throw conflict(target, winner.get());
            }
            throw e;
        }
    }

    /** 本任务所有活跃运行绑定版本写到的目标（目标 → 该运行版本）。 */
    public Map<FlinkSqlTargetIdentity, Integer> activeVersionedTargets(String taskId) {
        Map<FlinkSqlTargetIdentity, Integer> targets = new LinkedHashMap<>();
        for (FlinkSqlRunRecord run : runRepository.findActiveAll()) {
            if (!run.taskId().equals(taskId)) {
                continue;
            }
            FlinkSqlTaskVersionRecord bound = taskRepository.findVersion(run.taskId(), run.taskVersion())
                    .orElseThrow(() -> new IllegalStateException(
                            "Flink SQL 活跃运行绑定的版本不存在：run=" + run.id()
                                    + ", task=" + run.taskId() + ", v" + run.taskVersion()));
            targets.put(FlinkSqlTargetIdentity.of(readSpec(bound)), run.taskVersion());
        }
        return targets;
    }

    /** 按当前版本与活跃运行重算该任务的声明集合；终态释放与启动补建共用。 */
    @Transactional
    public void reconcileTaskClaims(String taskId) {
        Map<FlinkSqlTargetIdentity, Integer> desired = activeVersionedTargets(taskId);
        taskRepository.findById(taskId).ifPresent(task -> {
            FlinkSqlTaskVersionRecord current = taskRepository.findVersion(taskId, task.currentVersion())
                    .orElseThrow(() -> new IllegalStateException(
                            "Flink SQL 任务当前版本不存在：" + taskId + " v" + task.currentVersion()));
            desired.put(FlinkSqlTargetIdentity.of(readSpec(current)), task.currentVersion());
        });
        reconcileForTask(taskId, desired);
    }

    /** 删除任务时释放其全部正常声明；历史冲突占位不归属该任务，由巡检在全量重算时清理。 */
    @Transactional
    public void releaseAllForTask(String taskId) {
        claimRepository.deleteByTask(taskId);
    }

    /**
     * 供 CDC/ETL 保存/启动检查：目标被 Flink SQL 声明（含历史冲突占位）占用即拒绝。
     *
     * <p>只读取声明，不创建 CDC/ETL 声明，也不改变 CDC/ETL 之间的共享写政策。
     */
    public void assertTargetsUnclaimed(String sinkDatasourceId, List<String> qualifiedTables) {
        if (sinkDatasourceId == null || sinkDatasourceId.isBlank() || qualifiedTables == null) {
            return;
        }
        for (String table : qualifiedTables) {
            if (table == null || table.isBlank()) {
                continue;
            }
            FlinkSqlTargetIdentity target = new FlinkSqlTargetIdentity(sinkDatasourceId, table);
            claimRepository.findByTarget(target).ifPresent(claim -> {
                throw conflict(target, claim);
            });
        }
    }

    /**
     * 全量重算：迁移回填与后台巡检重试共用，幂等。
     *
     * <p>能唯一确定 owner 的目标补建/更新声明；多写入者目标写入冲突占位且不选赢家；
     * 无写入者的声明释放。无法解析的版本不参与清理，避免误释放。
     */
    @Transactional
    public int reconcileAll() {
        Map<FlinkSqlTargetIdentity, Map<String, Integer>> writers = new LinkedHashMap<>();
        boolean complete = true;
        for (FlinkSqlTaskVersionRecord current : taskRepository.findCurrentVersions()) {
            try {
                addWriter(writers, current, true);
            } catch (RuntimeException e) {
                complete = false;
                log.warn("读取 Flink SQL 当前版本目标失败 task={} v{}: {}",
                        current.taskId(), current.version(), safeMessage(e));
            }
        }
        for (FlinkSqlRunRecord run : runRepository.findActiveAll()) {
            Optional<FlinkSqlTaskVersionRecord> bound =
                    taskRepository.findVersion(run.taskId(), run.taskVersion());
            if (bound.isEmpty()) {
                complete = false;
                log.warn("Flink SQL 活跃运行绑定版本不可读 task={} v{} run={}",
                        run.taskId(), run.taskVersion(), run.id());
                continue;
            }
            try {
                addWriter(writers, bound.get(), false);
            } catch (RuntimeException e) {
                complete = false;
                log.warn("读取 Flink SQL 活跃运行目标失败 task={} v{}: {}",
                        run.taskId(), run.taskVersion(), safeMessage(e));
            }
        }

        int changes = 0;
        for (Map.Entry<FlinkSqlTargetIdentity, Map<String, Integer>> entry : writers.entrySet()) {
            FlinkSqlTargetIdentity target = entry.getKey();
            Map<String, Integer> byTask = entry.getValue();
            Optional<FlinkSqlTargetClaim> existing = claimRepository.findByTarget(target);
            if (byTask.size() == 1) {
                Map.Entry<String, Integer> only = byTask.entrySet().iterator().next();
                if (existing.isEmpty()) {
                    changes += claimRepository.insertIfAbsent(target, only.getKey(), only.getValue());
                } else if (existing.get().taskId() != null
                        && existing.get().taskId().equals(only.getKey())
                        && !Objects.equals(existing.get().taskVersion(), only.getValue())) {
                    changes += claimRepository.updateVersion(target, only.getKey(), only.getValue());
                }
                // 既有占位或其它 owner：保守保留，不自动选赢家。
            } else {
                if (existing.isPresent() && existing.get().taskId() != null) {
                    changes += claimRepository.deleteByTarget(target);
                    changes += claimRepository.insertIfAbsent(target, null, null);
                } else if (existing.isEmpty()) {
                    changes += claimRepository.insertIfAbsent(target, null, null);
                }
            }
        }
        if (complete) {
            for (FlinkSqlTargetClaim claim : claimRepository.findAll()) {
                if (!writers.containsKey(claim.target())) {
                    changes += claimRepository.deleteByTarget(claim.target());
                }
            }
        }
        return changes;
    }

    private void addWriter(Map<FlinkSqlTargetIdentity, Map<String, Integer>> writers,
                           FlinkSqlTaskVersionRecord version, boolean current) {
        FlinkSqlTargetIdentity target = FlinkSqlTargetIdentity.of(readSpec(version));
        Map<String, Integer> byTask = writers.computeIfAbsent(target, key -> new LinkedHashMap<>());
        if (current) {
            byTask.put(version.taskId(), version.version());
        } else {
            byTask.putIfAbsent(version.taskId(), version.version());
        }
    }

    private FlinkSqlTaskSpecDocument readSpec(FlinkSqlTaskVersionRecord record) {
        try {
            return objectMapper.readValue(record.specJson(), FlinkSqlTaskSpecDocument.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Flink SQL 任务快照反序列化失败: v" + record.version(), e);
        }
    }

    private ApiException conflict(FlinkSqlTargetIdentity target, FlinkSqlTargetClaim existing) {
        if (existing == null) {
            return new ApiException(HttpStatus.CONFLICT, ErrorCodes.FLINK_SQL_TARGET_CONFLICT,
                    "目标表 " + target.qualifiedTable() + "（数据源 " + target.sinkDatasourceId()
                            + "）已被占用；首期目标表独占，请更换目标表");
        }
        if (existing.taskId() == null) {
            return new ApiException(HttpStatus.CONFLICT, ErrorCodes.FLINK_SQL_TARGET_CONFLICT,
                    "目标表 " + target.qualifiedTable() + "（数据源 " + target.sinkDatasourceId()
                            + "）存在历史多写入者冲突（未指定 owner），已阻止新写入；请先人工处理历史冲突");
        }
        String name = taskRepository.findById(existing.taskId())
                .map(FlinkSqlTaskRecord::name).orElse("(已删除)");
        String version = existing.taskVersion() == null ? "?" : "v" + existing.taskVersion();
        return new ApiException(HttpStatus.CONFLICT, ErrorCodes.FLINK_SQL_TARGET_CONFLICT,
                "目标表 " + target.qualifiedTable() + "（数据源 " + target.sinkDatasourceId()
                        + "）已被任务「" + name + "」(" + existing.taskId() + ", " + version
                        + ") 占用；首期目标表独占，请更换目标表");
    }

    private static String safeMessage(RuntimeException e) {
        String message = e.getMessage();
        if (message == null || message.isBlank()) {
            message = e.getClass().getSimpleName();
        }
        return FlinkSqlSecretRedactor.tail(FlinkSqlSecretRedactor.redact(message), 300);
    }

    /** SQLite 的唯一约束错误经 Spring 可能仍是 UncategorizedSQLException，需要按实际驱动文案识别。 */
    private static boolean isTargetUniqueViolation(Throwable error) {
        Throwable current = error;
        int guard = 0;
        while (current != null && guard++ < 8) {
            String message = current.getMessage();
            if (message != null && message.contains("flink_sql_target_claim")
                    && (message.contains("UNIQUE constraint failed")
                    || message.contains("SQLITE_CONSTRAINT_PRIMARYKEY")
                    || message.contains("SQLITE_CONSTRAINT_UNIQUE")
                    || message.contains("PRIMARY KEY constraint failed"))) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }
}
