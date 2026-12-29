package com.dataark.server.task.flinksql;

import com.dataark.engine.flinksql.FlinkSqlProblem;
import com.dataark.engine.flinksql.FlinkSqlProblemCodes;
import com.dataark.engine.flinksql.FlinkSqlStatus;
import com.dataark.engine.flinksql.FlinkSqlValidationResult;
import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.api.ErrorCodes;
import com.dataark.server.common.audit.ActorContext;
import com.dataark.server.common.audit.AuditLogRepository;
import com.dataark.server.task.TaskRepository;
import com.dataark.server.task.TaskService;
import com.dataark.server.task.flinksql.FlinkSqlServerIdAllocator.ServerIdPair;
import com.dataark.server.task.flinksql.FlinkSqlValidateService.Evaluation;
import com.dataark.server.task.flinksql.dto.FlinkSqlSaveTaskRequest;
import com.dataark.server.task.flinksql.dto.FlinkSqlTaskVersionView;
import com.dataark.server.task.flinksql.dto.FlinkSqlTaskView;
import com.dataark.server.task.flinksql.dto.FlinkSqlValidateRequest;
import com.dataark.server.task.flinksql.dto.FlinkSqlValidateResponse;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Flink SQL 任务与版本服务。
 *
 * <p>保存/更新/复验都会调用 {@link FlinkSqlValidateService#evaluate} 重新读取元数据、
 * 重新解析/校验/渲染；客户端只能提交用户原始输入，规范化查询模型、预览、校验结论、
 * 结构指纹与 server-id 全部由本服务派生。版本行只 INSERT，数据库触发器兜底不可变。
 */
@Service
public class FlinkSqlTaskService {

    private static final int RULES_VERSION = 1;
    private static final String ID_PREFIX = "fsql_";
    private static final String VERSION_ID_PREFIX = "fsqlv_";

    private final FlinkSqlTaskRepository taskRepository;
    private final FlinkSqlValidateService validateService;
    private final FlinkSqlServerIdAllocator serverIdAllocator;
    private final FlinkSqlRunGuard runGuard;
    private final TaskService taskService;
    private final AuditLogRepository auditLogRepository;
    private final ObjectMapper objectMapper;

    public FlinkSqlTaskService(FlinkSqlTaskRepository taskRepository,
                               FlinkSqlValidateService validateService,
                               FlinkSqlServerIdAllocator serverIdAllocator,
                               FlinkSqlRunGuard runGuard,
                               TaskService taskService,
                               AuditLogRepository auditLogRepository,
                               ObjectMapper objectMapper) {
        this.taskRepository = taskRepository;
        this.validateService = validateService;
        this.serverIdAllocator = serverIdAllocator;
        this.runGuard = runGuard;
        this.taskService = taskService;
        this.auditLogRepository = auditLogRepository;
        this.objectMapper = objectMapper;
    }

    // ------------------------------------------------------------------ 查询

    public List<FlinkSqlTaskView> list() {
        List<FlinkSqlTaskRecord> tasks = taskRepository.findAll();
        return tasks.stream().map(task -> {
            FlinkSqlTaskVersionRecord current = taskRepository.findVersion(task.id(),
                            task.currentVersion())
                    .orElseThrow(() -> new IllegalStateException(
                            "Flink SQL 任务当前版本不存在: " + task.id() + " v" + task.currentVersion()));
            return toTaskView(task, current);
        }).toList();
    }

    public FlinkSqlTaskView get(String id) {
        FlinkSqlTaskRecord task = requireTask(id);
        FlinkSqlTaskVersionRecord current = requireVersion(id, task.currentVersion());
        return toTaskView(task, current);
    }

    public List<FlinkSqlTaskVersionView> versions(String id) {
        requireTask(id);
        return taskRepository.findVersions(id).stream().map(this::toVersionView).toList();
    }

    public FlinkSqlTaskVersionView version(String id, int version) {
        requireTask(id);
        return toVersionView(requireVersion(id, version));
    }

    /**
     * 以已保存的当前版本重新执行同口径校验，并比对保存时的结构指纹。
     *
     * <p>结构漂移追加 {@code F180} 并使结论为 FAILED；不改变已保存版本，
     * 用户确认后应重新保存生成新版本。
     */
    public FlinkSqlValidateResponse validateStored(String id) {
        FlinkSqlTaskRecord task = requireTask(id);
        FlinkSqlTaskVersionRecord current = requireVersion(id, task.currentVersion());
        FlinkSqlTaskSpecDocument spec = readSpec(current);
        FlinkSqlValidateRequest request = new FlinkSqlValidateRequest(
                spec.sourceDatasourceId(), spec.leftTable(), spec.rightTable(),
                spec.sinkDatasourceId(), spec.sinkTable(), spec.sqlText());
        Evaluation evaluation = validateService.evaluate(request, spec.leftServerId(),
                spec.rightServerId(), spec.labelPrefix());

        List<FlinkSqlProblem> problems = new ArrayList<>(evaluation.result().problems());
        boolean drift = false;
        if (evaluation.metadataComplete()) {
            drift |= drift(problems, "leftTable", "左表",
                    spec.leftFingerprint(), evaluation.leftFingerprint());
            drift |= drift(problems, "rightTable", "右表",
                    spec.rightFingerprint(), evaluation.rightFingerprint());
            drift |= drift(problems, "sinkTable", "目标表",
                    spec.targetFingerprint(), evaluation.targetFingerprint());
        }
        Evaluation effective = evaluation;
        if (drift) {
            FlinkSqlValidationResult changed = new FlinkSqlValidationResult(
                    FlinkSqlStatus.FAILED, List.copyOf(problems), null, null,
                    evaluation.result().l4());
            effective = new Evaluation(evaluation.request(), evaluation.source(),
                    evaluation.sink(), evaluation.leftSchema(), evaluation.rightSchema(),
                    evaluation.sinkSchema(), evaluation.leftTable(), evaluation.rightTable(),
                    evaluation.sinkTable(), changed, evaluation.metadataComplete(),
                    evaluation.leftFingerprint(), evaluation.rightFingerprint(),
                    evaluation.targetFingerprint());
        }
        FlinkSqlValidateResponse response = validateService.response(effective);
        String codes = response.problems().stream()
                .map(FlinkSqlValidateResponse.Problem::code).distinct().limit(12)
                .collect(Collectors.joining(","));
        auditLogRepository.record("FLINK_SQL_VALIDATE", "flink_sql_task", id,
                "task=" + id + ",version=" + task.currentVersion()
                        + ",status=" + response.status()
                        + (codes.isEmpty() ? "" : ",problems=" + codes));
        return response;
    }

    // ------------------------------------------------------------------ 写

    @Transactional
    public FlinkSqlTaskView create(FlinkSqlSaveTaskRequest request) {
        String name = normalizedName(request.name());
        if (taskRepository.existsByName(name, null)) {
            throw ApiException.conflict("任务名称已存在：" + name);
        }
        String id = ID_PREFIX + randomSuffix();
        int versionNumber = 1;
        String labelPrefix = labelPrefix(id, versionNumber);
        ServerIdPair ids = serverIdAllocator.allocatePair(null);
        serverIdAllocator.ensureAvailable(null, ids.left(), ids.right());

        Evaluation evaluation = validateService.evaluate(toValidateRequest(request),
                ids.left(), ids.right(), labelPrefix);
        requirePassed(evaluation);
        FlinkSqlTaskSpecDocument spec = buildSpec(evaluation, request.sqlText(), ids, labelPrefix);
        ensureTargetExclusive(id, spec);

        Instant now = Instant.now();
        String actor = ActorContext.current();
        FlinkSqlTaskRecord task = new FlinkSqlTaskRecord(id, name, blankToNull(request.description()),
                request.sourceDatasourceId(), request.sinkDatasourceId(), versionNumber,
                ids.left(), ids.right(), actor, now, now);
        FlinkSqlTaskVersionRecord version = versionRecord(id, versionNumber, spec, now, actor);
        taskRepository.insert(task);
        taskRepository.insertVersion(version);
        auditLogRepository.record("FLINK_SQL_TASK_CREATE", "flink_sql_task", id,
                "name=" + name + ",version=" + versionNumber + ",target=" + qualifiedTarget(spec));
        return toTaskView(task, version);
    }

    @Transactional
    public FlinkSqlTaskView update(String id, FlinkSqlSaveTaskRequest request) {
        FlinkSqlTaskRecord existing = requireTask(id);
        String name = normalizedName(request.name());
        if (taskRepository.existsByName(name, id)) {
            throw ApiException.conflict("任务名称已存在：" + name);
        }
        int nextVersion = existing.currentVersion() + 1;
        String labelPrefix = labelPrefix(id, nextVersion);

        Evaluation evaluation = validateService.evaluate(toValidateRequest(request),
                existing.leftServerId(), existing.rightServerId(), labelPrefix);
        requirePassed(evaluation);
        serverIdAllocator.ensureAvailable(id, existing.leftServerId(), existing.rightServerId());
        ServerIdPair ids = new ServerIdPair(existing.leftServerId(), existing.rightServerId());
        FlinkSqlTaskSpecDocument spec = buildSpec(evaluation, request.sqlText(), ids, labelPrefix);
        ensureTargetExclusive(id, spec);

        Instant now = Instant.now();
        String actor = ActorContext.current();
        FlinkSqlTaskRecord updated = new FlinkSqlTaskRecord(id, name,
                blankToNull(request.description()), request.sourceDatasourceId(),
                request.sinkDatasourceId(), nextVersion, existing.leftServerId(),
                existing.rightServerId(), existing.createdBy(), existing.createdAt(), now);
        FlinkSqlTaskVersionRecord version = versionRecord(id, nextVersion, spec, now, actor);
        int changed = taskRepository.update(updated);
        if (changed == 0) {
            throw ApiException.notFound("Flink SQL 任务不存在：" + id);
        }
        taskRepository.insertVersion(version);
        auditLogRepository.record("FLINK_SQL_TASK_UPDATE", "flink_sql_task", id,
                "name=" + name + ",version=" + nextVersion + ",target=" + qualifiedTarget(spec));
        return toTaskView(updated, version);
    }

    @Transactional
    public void delete(String id) {
        FlinkSqlTaskRecord task = requireTask(id);
        if (runGuard.hasActiveRun(id)) {
            throw new ApiException(HttpStatus.CONFLICT, ErrorCodes.FLINK_SQL_TASK_ACTIVE_RUN,
                    "Flink SQL 任务「" + task.name() + "」存在活跃运行，不能删除；请先停止运行");
        }
        if (!taskRepository.deleteById(id)) {
            throw ApiException.notFound("Flink SQL 任务不存在：" + id);
        }
        auditLogRepository.record("FLINK_SQL_TASK_DELETE", "flink_sql_task", id,
                "name=" + task.name() + ",version=" + task.currentVersion());
    }

    // ------------------------------------------------------------------ 独占检查

    /**
     * 目标 Doris 表独占：其它 CDC/ETL/SQL 任务以及其它 Flink SQL 任务的当前版本写同一张表时拒绝。
     */
    private void ensureTargetExclusive(String taskId, FlinkSqlTaskSpecDocument spec) {
        String target = qualifiedTarget(spec);
        LinkedHashSet<String> conflicts = new LinkedHashSet<>();
        for (FlinkSqlTaskVersionRecord version : taskRepository.findCurrentVersions()) {
            if (version.taskId().equals(taskId)) {
                continue;
            }
            FlinkSqlTaskSpecDocument other = readSpec(version);
            if (target.equals(qualifiedTarget(other))) {
                String name = taskRepository.findById(version.taskId())
                        .map(FlinkSqlTaskRecord::name).orElse("(已删除)");
                conflicts.add(name + "(" + version.taskId() + ")");
            }
        }
        // 现有 CDC/ETL/SQL 任务当前版本：复用 TaskService 的写入者扫描，口径一致。
        conflicts.addAll(taskService.sinkTableWriters(taskId, target));
        if (!conflicts.isEmpty()) {
            throw new ApiException(HttpStatus.CONFLICT, ErrorCodes.FLINK_SQL_TARGET_CONFLICT,
                    "目标表 " + target + " 已被其它任务占用："
                            + String.join("、", conflicts) + "；首期目标表独占，请更换目标表");
        }
    }

    // ------------------------------------------------------------------ 构造/校验辅助

    private static FlinkSqlValidateRequest toValidateRequest(FlinkSqlSaveTaskRequest request) {
        return new FlinkSqlValidateRequest(request.sourceDatasourceId(), request.leftTable(),
                request.rightTable(), request.sinkDatasourceId(), request.sinkTable(),
                request.sqlText());
    }

    private static void requirePassed(Evaluation evaluation) {
        if (evaluation.passed()) {
            return;
        }
        String status = evaluation.result().status().name();
        String problems = evaluation.result().problems().stream()
                .map(problem -> problem.code() + " " + problem.message())
                .distinct().limit(8).collect(Collectors.joining("；"));
        throw ApiException.badRequest("Flink SQL 校验未通过（" + status + "）："
                + (problems.isEmpty() ? "未满足保存条件" : problems));
    }

    private static FlinkSqlTaskSpecDocument buildSpec(Evaluation evaluation, String sqlText,
                                                      ServerIdPair ids, String labelPrefix) {
        if (evaluation.result().query() == null) {
            throw ApiException.badRequest("Flink SQL 校验未通过：未派生规范化查询模型");
        }
        String sourceDatabase = evaluation.source().database();
        if (isBlank(sourceDatabase)) {
            sourceDatabase = evaluation.leftSchema().database();
        }
        String sinkDatabase = evaluation.sink().database();
        if (isBlank(sinkDatabase)) {
            sinkDatabase = evaluation.sinkSchema().database();
        }
        return new FlinkSqlTaskSpecDocument(
                RULES_VERSION,
                evaluation.request().sourceDatasourceId(),
                evaluation.request().sinkDatasourceId(),
                sourceDatabase,
                sinkDatabase,
                evaluation.leftTable(),
                evaluation.rightTable(),
                evaluation.sinkTable(),
                ids.left(),
                ids.right(),
                labelPrefix,
                sqlText,
                evaluation.result().query(),
                evaluation.result().previewSql(),
                evaluation.leftFingerprint(),
                evaluation.rightFingerprint(),
                evaluation.targetFingerprint());
    }

    private static String qualifiedTarget(FlinkSqlTaskSpecDocument spec) {
        if (isBlank(spec.sinkDatabase())) {
            return spec.sinkTable();
        }
        if (spec.sinkTable() != null && spec.sinkTable().contains(".")) {
            return spec.sinkTable();
        }
        return spec.sinkDatabase() + "." + spec.sinkTable();
    }

    private static boolean drift(List<FlinkSqlProblem> problems, String field, String label,
                                 String savedFingerprint, String currentFingerprint) {
        if (Objects.equals(savedFingerprint, currentFingerprint)) {
            return false;
        }
        problems.add(new FlinkSqlProblem(FlinkSqlProblemCodes.STRUCTURE_CHANGED, field,
                "已保存版本的" + label + "结构指纹与当前元数据不一致（结构已变化）",
                "确认结构变化符合预期后，重新校验该 SQL 并保存新版本；不要用旧版本启动"));
        return true;
    }

    private FlinkSqlTaskVersionRecord versionRecord(String taskId, int version,
                                                    FlinkSqlTaskSpecDocument spec,
                                                    Instant now, String actor) {
        String specJson = writeSpec(spec);
        return new FlinkSqlTaskVersionRecord(
                VERSION_ID_PREFIX + randomSuffix(), taskId, version, specJson,
                TaskRepository.checksumOf(specJson), spec.previewSql(), now, actor);
    }

    private String writeSpec(FlinkSqlTaskSpecDocument spec) {
        try {
            return objectMapper.writeValueAsString(spec);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Flink SQL 任务快照序列化失败", e);
        }
    }

    private FlinkSqlTaskSpecDocument readSpec(FlinkSqlTaskVersionRecord record) {
        try {
            return objectMapper.readValue(record.specJson(), FlinkSqlTaskSpecDocument.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Flink SQL 任务快照反序列化失败: v" + record.version(), e);
        }
    }

    private FlinkSqlTaskRecord requireTask(String id) {
        return taskRepository.findById(id)
                .orElseThrow(() -> ApiException.notFound("Flink SQL 任务不存在：" + id));
    }

    private FlinkSqlTaskVersionRecord requireVersion(String taskId, int version) {
        return taskRepository.findVersion(taskId, version)
                .orElseThrow(() -> ApiException.notFound("Flink SQL 任务版本不存在：v" + version));
    }

    private FlinkSqlTaskView toTaskView(FlinkSqlTaskRecord task,
                                        FlinkSqlTaskVersionRecord current) {
        return new FlinkSqlTaskView(task.id(), task.name(), task.description(),
                task.sourceDatasourceId(), task.sinkDatasourceId(), task.currentVersion(),
                task.leftServerId(), task.rightServerId(), task.createdBy(), task.createdAt(),
                task.updatedAt(), current.checksum(), current.createdAt(), current.createdBy(),
                readSpec(current));
    }

    private FlinkSqlTaskVersionView toVersionView(FlinkSqlTaskVersionRecord record) {
        return new FlinkSqlTaskVersionView(record.version(), record.checksum(),
                record.createdAt(), record.createdBy(), record.sqlPreviewMasked(),
                readSpec(record));
    }

    private static String normalizedName(String name) {
        String value = name == null ? "" : name.trim();
        if (value.isEmpty()) {
            throw ApiException.badRequest("请填写任务名称");
        }
        return value;
    }

    private static String labelPrefix(String taskId, int version) {
        String shortId = taskId.startsWith(ID_PREFIX) ? taskId.substring(ID_PREFIX.length()) : taskId;
        return "dataark-fsql-" + shortId + "-v" + version;
    }

    private static String randomSuffix() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
