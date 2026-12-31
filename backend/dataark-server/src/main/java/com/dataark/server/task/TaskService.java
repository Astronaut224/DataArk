package com.dataark.server.task;

import com.dataark.engine.pipeline.FlinkCdcYamlGenerator;
import com.dataark.engine.spec.TaskSpec;
import com.dataark.engine.spec.TaskSpecException;
import com.dataark.engine.spec.TaskSpecValidator;
import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.audit.ActorContext;
import com.dataark.server.common.audit.AuditLogRepository;
import com.dataark.server.datasource.DataSourceRecord;
import com.dataark.server.datasource.DataSourceRepository;
import com.dataark.server.datasource.DataSourceType;
import com.dataark.server.metadata.SqlIdentifiers;
import com.dataark.server.task.dto.ColumnMappingRequest;
import com.dataark.server.task.dto.SaveTaskRequest;
import com.dataark.server.task.dto.TableRouteRequest;
import com.dataark.server.task.dto.TaskValidationResult;
import com.dataark.server.task.dto.TaskVersionView;
import com.dataark.server.task.dto.TaskView;
import com.dataark.server.task.flinksql.FlinkSqlTargetClaimService;
import com.dataark.server.task.run.RunRecord;
import com.dataark.server.task.run.RunRepository;
import com.dataark.server.task.spec.ColumnMapping;
import com.dataark.server.task.spec.ComputedColumnSpec;
import com.dataark.server.task.spec.EtlTableConfig;
import com.dataark.server.task.spec.FilterSpec;
import com.dataark.server.task.spec.TableRouteSpec;
import com.dataark.server.task.spec.TaskSpecDocument;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 任务编排服务（T005）。
 *
 * <p>核心约束：
 * <ul>
 *   <li><b>版本不可变</b>：每次修改追加一条 {@code sync_task_version}，旧版本永不更新
 *       （数据库层还有 BEFORE UPDATE 触发器兜底）；</li>
 *   <li><b>一次返回全部问题</b>：校验复用引擎 {@code TaskSpecValidator}，避免「改一个报一个」；</li>
 *   <li><b>快照不含凭据</b>：{@code spec_json} 只存数据源 ID，密码在提交时解密；</li>
 *   <li><b>预览必脱敏</b>：任何返回给前端的 YAML 都由 {@code generateRedacted} 生成。</li>
 * </ul>
 */
@Service
public class TaskService {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(TaskService.class);

    private static final int DEFAULT_PARALLELISM = 1;
    private static final String DEFAULT_SCHEMA_BEHAVIOR = "lenient";

    private final TaskRepository taskRepository;
    private final DataSourceRepository datasourceRepository;
    private final TaskSpecAssembler assembler;
    private final ObjectMapper objectMapper;
    private final AuditLogRepository auditLogRepository;
    private final TaskProperties taskProperties;
    private final com.dataark.server.config.EngineProperties engineProperties;
    private final com.dataark.server.task.etl.EtlGate etlGate;
    private final com.dataark.server.task.etl.EtlConfigValidator etlConfigValidator;
    private final com.dataark.server.task.etl.EtlSqlCompiler etlSqlCompiler;
    private final com.dataark.server.metadata.MetadataService metadataService;
    /** 并行度护栏（2026-12-12）：并行度 &gt; 1 时增量会静默丢失，默认只允许 1。 */
    private final com.dataark.server.task.run.ParallelismGuardProperties parallelismGuard;
    private final RunRepository runRepository;
    private final FlinkSqlTargetClaimService flinkSqlTargetClaims;

    /** server-id 分配空间：从 5400 起，每任务占 {@link #SERVER_ID_STEP} 个号，共 1000 个区间。 */
    static final int SERVER_ID_BASE = 5400;
    static final int SERVER_ID_STEP = 10;
    static final int SERVER_ID_SLOTS = 1000;
    /** 一个区间内用掉 5 个 server-id（5400-5404），与 T005 一致。 */
    static final int SERVER_ID_SPAN = 4;
    /** MySQL server_id 上限（32 位无符号）。 */
    static final long SERVER_ID_MAX = 4_294_967_295L;
    private static final String SERVER_ID_PATTERN = "\\d{1,10}(-\\d{1,10})?";

    @org.springframework.beans.factory.annotation.Autowired
    public TaskService(
            TaskRepository taskRepository,
            DataSourceRepository datasourceRepository,
            TaskSpecAssembler assembler,
            ObjectMapper objectMapper,
            AuditLogRepository auditLogRepository,
            TaskProperties taskProperties,
            com.dataark.server.config.EngineProperties engineProperties,
            com.dataark.server.task.etl.EtlGate etlGate,
            com.dataark.server.task.etl.EtlConfigValidator etlConfigValidator,
            com.dataark.server.metadata.MetadataService metadataService,
            com.dataark.server.task.run.ParallelismGuardProperties parallelismGuard,
            com.dataark.server.task.etl.EtlSqlCompiler etlSqlCompiler,
            RunRepository runRepository,
            FlinkSqlTargetClaimService flinkSqlTargetClaims) {
        this.taskRepository = taskRepository;
        this.datasourceRepository = datasourceRepository;
        this.assembler = assembler;
        this.objectMapper = objectMapper;
        this.auditLogRepository = auditLogRepository;
        this.taskProperties = taskProperties;
        this.engineProperties = engineProperties;
        this.etlGate = etlGate;
        this.etlConfigValidator = etlConfigValidator;
        this.metadataService = metadataService;
        this.parallelismGuard = parallelismGuard;
        this.etlSqlCompiler = etlSqlCompiler;
        this.runRepository = runRepository;
        this.flinkSqlTargetClaims = flinkSqlTargetClaims;
    }

    /**
     * 兼容构造：不含 ETL 依赖（既有测试与不使用 ETL 的装配）。
     *
     * <p>一旦文档启用 ETL 却没注入依赖，{@link #validateEtl} 会明确报错，
     * 而不是静默跳过校验。
     */
    public TaskService(
            TaskRepository taskRepository,
            DataSourceRepository datasourceRepository,
            TaskSpecAssembler assembler,
            ObjectMapper objectMapper,
            AuditLogRepository auditLogRepository,
            TaskProperties taskProperties,
            com.dataark.server.config.EngineProperties engineProperties) {
        this(taskRepository, datasourceRepository, assembler, objectMapper, auditLogRepository,
                taskProperties, engineProperties, null, null, null, null, null, null, null);
    }

    // ------------------------------------------------------------------ 写

    @Transactional
    public TaskView create(SaveTaskRequest request) {
        Validated validated = validate(request, null, null, true);
        if (!validated.problems().isEmpty()) {
            throw ApiException.badRequest(String.join("；", validated.problems()));
        }
        assertNoFlinkSqlTargetClaim(validated.document());

        String id = "task_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        Instant now = Instant.now();
        TaskRecord task = new TaskRecord(
                id,
                request.name().trim(),
                blankToNull(request.description()),
                request.sourceDatasourceId(),
                request.sinkDatasourceId(),
                TaskStatus.DISABLED,
                1,
                validated.document().parallelism(),
                validated.document().schemaChangeBehavior(),
                validated.document().serverId(),
                now,
                now);
        taskRepository.insert(task);
        TaskVersionRecord version = versionRecord(id, 1, validated.document(), validated.yamlPreview(), now);
        taskRepository.insertVersion(version);
        // 任务是最核心的业务对象，创建/修改/删除必须可追溯（B41 补记）。
        // 与业务写入同一事务：回滚了就不该留下「已创建」的审计。
        auditLogRepository.record("TASK_CREATE", "task", id,
                "name=" + task.name() + ",version=" + version.version()
                        + sharedWriteAuditSuffix(validated.document(), id)
                        + etlAuditSuffix(validated.document()));
        return toView(task, version, validated.source(), validated.sink(),
                conflictWarnings(validated.document(), id));
    }

    /** 修改 = 追加新版本；旧版本保持不变。 */
    @Transactional
    public TaskView update(String id, SaveTaskRequest request) {
        TaskRecord existing = taskRepository.findById(id)
                .orElseThrow(() -> ApiException.notFound("任务不存在: " + id));
        // 关闭 ETL 时保护已有 ETL 任务：即使请求体去掉了 ETL 配置，也不能静默生成
        // 一份“去 ETL”的新版本（ADR-0066 运行时开关的关闭语义，规格 #25 D4）。
        if (etlGate != null && !etlGate.enabled()) {
            TaskVersionRecord current = taskRepository.findVersion(id, existing.currentVersion()).orElse(null);
            if (current != null && readDocument(current).etlEnabled()) {
                throw new com.dataark.server.task.etl.EtlGate.EtlDisabledException();
            }
        }

        Validated validated = validate(request, id, existing.serverId(), true);
        if (!validated.problems().isEmpty()) {
            throw ApiException.badRequest(String.join("；", validated.problems()));
        }
        assertNoFlinkSqlTargetClaim(validated.document());

        int nextVersion = existing.currentVersion() + 1;
        Instant now = Instant.now();
        TaskRecord updated = new TaskRecord(
                existing.id(),
                request.name().trim(),
                blankToNull(request.description()),
                request.sourceDatasourceId(),
                request.sinkDatasourceId(),
                existing.status(),
                nextVersion,
                validated.document().parallelism(),
                validated.document().schemaChangeBehavior(),
                validated.document().serverId(),
                existing.createdAt(),
                now);
        taskRepository.update(updated);
        TaskVersionRecord version = versionRecord(id, nextVersion, validated.document(), validated.yamlPreview(), now);
        taskRepository.insertVersion(version);
        auditLogRepository.record("TASK_UPDATE", "task", id,
                "name=" + updated.name() + ",version=" + nextVersion
                        + ",previous=" + existing.currentVersion()
                        + sharedWriteAuditSuffix(validated.document(), id)
                        + etlAuditSuffix(validated.document()));
        return toView(updated, version, validated.source(), validated.sink());
    }

    @Transactional
    public void delete(String id) {
        TaskRecord existing = taskRepository.findById(id)
                .orElseThrow(() -> ApiException.notFound("任务不存在: " + id));
        if (!taskRepository.delete(id)) {
            throw ApiException.notFound("任务不存在: " + id);
        }
        // 删除是不可逆动作，审计里必须留下「谁删了哪个任务」（名字也记下来，
        // 否则任务行没了就只剩一个不可读的 id）
        auditLogRepository.record("TASK_DELETE", "task", id,
                "name=" + existing.name() + ",version=" + existing.currentVersion());
    }

    // ------------------------------------------------------------------ 读

    /**
     * 任务列表（B08：查询数与任务数无关）。
     *
     * <p>原来是 1 + 3N 次查询（每个任务各查版本、源库、目标库）。任务上百后列表明显变慢，
     * 而且慢在"次数"上——单次查询都很快，瓶颈是往返。
     *
     * <p>现在固定 3 次：任务、所有任务的当前版本（join 一次取回）、涉及的数据源（按 id 批取）。
     * 数据源通常几十个、任务上百，所以按 id 批量取而不是整表取出。
     */
    public List<TaskView> list() {
        List<TaskRecord> tasks = taskRepository.findAll();
        if (tasks.isEmpty()) {
            return List.of();
        }

        Map<String, TaskVersionRecord> currentVersions = taskRepository.findCurrentVersions().stream()
                .collect(java.util.stream.Collectors.toMap(
                        TaskVersionRecord::taskId, version -> version, (first, second) -> first));

        Set<String> datasourceIds = new HashSet<>();
        for (TaskRecord task : tasks) {
            datasourceIds.add(task.sourceDatasourceId());
            datasourceIds.add(task.sinkDatasourceId());
        }
        Map<String, DataSourceRecord> datasources = datasourceRepository.findByIds(datasourceIds).stream()
                .collect(java.util.stream.Collectors.toMap(
                        DataSourceRecord::id, datasource -> datasource, (first, second) -> first));

        return tasks.stream()
                .map(task -> toView(task,
                        currentVersions.get(task.id()),
                        datasources.get(task.sourceDatasourceId()),
                        datasources.get(task.sinkDatasourceId())))
                .toList();
    }

    public TaskView get(String id) {
        TaskRecord task = taskRepository.findById(id)
                .orElseThrow(() -> ApiException.notFound("任务不存在: " + id));
        TaskVersionRecord latest = taskRepository.findVersion(id, task.currentVersion()).orElse(null);
        DataSourceRecord source = datasourceRepository.findById(task.sourceDatasourceId()).orElse(null);
        DataSourceRecord sink = datasourceRepository.findById(task.sinkDatasourceId()).orElse(null);
        return toView(task, latest, source, sink);
    }

    public List<TaskVersionView> versions(String id) {
        requireTask(id);
        return taskRepository.findVersions(id).stream().map(this::toVersionView).toList();
    }

    public TaskVersionView version(String id, int version) {
        requireTask(id);
        TaskVersionRecord record = taskRepository.findVersion(id, version)
                .orElseThrow(() -> ApiException.notFound("版本不存在: v" + version));
        return toVersionView(record);
    }

    /** 未落库的草稿试校验：用于前端「试校验」按钮，不产生版本。 */
    public TaskValidationResult validateDraft(SaveTaskRequest request) {
        Validated validated = validate(request, null, null, false);
        return new TaskValidationResult(validated.problems().isEmpty(), validated.problems(),
                validated.yamlPreview(), conflictWarnings(validated.document(), null));
    }

    /** 对已保存任务的当前版本重新校验（数据源可能已变更）。 */
    public TaskValidationResult validateStored(String id) {
        TaskRecord task = requireTask(id);
        TaskVersionRecord latest = taskRepository.findVersion(id, task.currentVersion())
                .orElseThrow(() -> ApiException.notFound("任务版本不存在: v" + task.currentVersion()));
        TaskSpecDocument document = readDocument(latest);

        SaveTaskRequest asRequest = new SaveTaskRequest(
                task.name(),
                task.description(),
                document.sourceDatasourceId(),
                document.sinkDatasourceId(),
                document.routes().stream()
                        .map(route -> new TableRouteRequest(
                                route.sourceTable(),
                                route.sinkTable(),
                                route.columns().stream()
                                        .map(column -> new ColumnMappingRequest(
                                                column.sourceColumn(), column.sinkColumn()))
                                        .toList()))
                        .toList(),
                document.parallelism(),
                document.schemaChangeBehavior(),
                document.serverId(),
                document.sequenceColumn(),
                document.partialColumnUpdate(),
                document.sharedTableWriteAcknowledged());
        Validated validated = validate(asRequest, id, document.serverId(), false);
        return new TaskValidationResult(validated.problems().isEmpty(), validated.problems(),
                validated.yamlPreview(), conflictWarnings(validated.document(), id));
    }

    /**
     * 同表「部分列写入」的列重叠提示（ADR-0046）。
     *
     * <p>为什么需要它：部分列更新让"一个任务只写几列"成为常规做法，于是同一张目标表
     * 可能被多个任务分别写不同列。**列不重叠是安全的，重叠则会互相覆盖**（后到者赢），
     * 而平台不做跨任务的列级互斥——这种冲突在运行起来之后很难看出来。
     *
     * <p>判定规则：
     * <ul>
     *   <li>只比较**同一张目标表**（{@code db.table}）；</li>
     *   <li>两边都是全列（空映射）→ 跳过：那是既有的"同表双写"限制，不属于列重叠；</li>
     *   <li>一方全列、另一方部分列 → 也算重叠（全列任务会写掉对方的列），全列侧记为"全部列"；</li>
     *   <li>两边都部分列 → 取目标列交集。</li>
     * </ul>
     *
     * <p>这是**提示**不是错误：重叠有时是刻意的（例如切割同一业务实体的不同字段来源），
     * 由用户判断。用 {@code findCurrentVersions()} 批量取，避免逐任务查询。
     *
     * @param excludeTaskId 更新时排除自己，避免"自己和自己冲突"
     */
    /**
     * 除本任务外，还有哪些任务在写这张目标表（**归属范围护栏**，P4 §2.5）。
     *
     * <p>为什么删除式修复要看它：目标表被多个任务共享时（ADR-0047 已确认共享写入），
     * 本任务核对出来的"多余键"可能是**别的任务负责的行**——按本任务的差集去删，
     * 删掉的就是别人维护的数据，而且不可逆。
     *
     * @param taskId   本任务（会被排除）
     * @param sinkTable 目标表（{@code db.table}）
     * @return 形如 {@code "订单同步(task_ab12)"} 的描述清单；为空表示这张表只有本任务在写
     */
    public List<String> sinkTableWriters(String taskId, String sinkTable) {
        return sinkTableWriters(taskId, null, sinkTable);
    }

    /**
     * 同上，并限定目标数据源；不同数据源上的同名表不视为同一目标。
     *
     * @param sinkDatasourceId 目标数据源 ID；null 表示不按数据源过滤（兼容既有调用）
     */
    public List<String> sinkTableWriters(String taskId, String sinkDatasourceId, String sinkTable) {
        if (sinkTable == null || sinkTable.isBlank()) {
            return List.of();
        }
        List<String> writers = new ArrayList<>();
        for (TaskVersionRecord version : taskRepository.findCurrentVersions()) {
            if (version.taskId().equals(taskId)) {
                continue;
            }
            TaskRecord otherTask = taskRepository.findById(version.taskId()).orElse(null);
            if (sinkDatasourceId != null
                    && (otherTask == null || !sinkDatasourceId.equals(otherTask.sinkDatasourceId()))) {
                continue;
            }
            TaskSpecDocument otherDocument;
            try {
                otherDocument = readDocument(version);
            } catch (RuntimeException e) {
                // 单个任务的快照坏了不应该让护栏整体失效：宁可少报一个写入者，
                // 也不能因为别人配置坏了就允许删除（这里保守跳过，异常在日志里可见）
                log.warn("读取任务 {} 的快照失败，跳过共享表判定：{}", version.taskId(), e.getMessage());
                continue;
            }
            boolean writes = otherDocument.routes().stream()
                    .anyMatch(route -> sinkTable.equals(route.sinkTable()));
            if (writes) {
                String name = otherTask == null ? "(已删除)" : otherTask.name();
                writers.add(name + "(" + version.taskId() + ")");
            }
        }
        return writers;
    }

    /**
     * 除本任务外，写这张目标表的 CDC/ETL 当前版本**或活跃运行绑定的旧版本**。
     *
     * <p>仅供 Flink SQL 目标独占反向检查使用；不改变 CDC/ETL 之间共享写确认/部分列/严格模式，
     * 也不影响删除/核对复用的 {@link #sinkTableWriters(String, String)} 既有口径。
     */
    public List<String> sinkTableWritersIncludingActive(String taskId, String sinkDatasourceId,
                                                         String sinkTable) {
        List<String> writers = new ArrayList<>(
                sinkTableWriters(taskId, sinkDatasourceId, sinkTable));
        if (runRepository == null || sinkTable == null || sinkTable.isBlank()) {
            return writers;
        }
        for (RunRecord run : runRepository.findActiveAll()) {
            if (run.taskId().equals(taskId)) {
                continue;
            }
            TaskRecord otherTask = taskRepository.findById(run.taskId()).orElse(null);
            if (sinkDatasourceId != null
                    && (otherTask == null || !sinkDatasourceId.equals(otherTask.sinkDatasourceId()))) {
                continue;
            }
            if (otherTask != null && otherTask.currentVersion() == run.taskVersion()) {
                continue; // 当前版本扫描已覆盖
            }
            TaskSpecDocument otherDocument;
            try {
                otherDocument = documentOfVersion(run.taskId(), run.taskVersion());
            } catch (RuntimeException e) {
                log.warn("读取活跃运行 {} 绑定的任务 {} v{} 快照失败：{}",
                        run.id(), run.taskId(), run.taskVersion(), e.getMessage());
                String name = otherTask == null ? "(已删除)" : otherTask.name();
                writers.add(name + "(" + run.taskId() + ", v" + run.taskVersion()
                        + ", 活跃运行，版本不可读)");
                continue;
            }
            boolean writes = otherDocument.routes().stream()
                    .anyMatch(route -> sinkTable.equals(route.sinkTable()));
            if (writes) {
                String name = otherTask == null ? "(已删除)" : otherTask.name();
                writers.add(name + "(" + run.taskId() + ", v" + run.taskVersion() + ", 活跃运行)");
            }
        }
        return writers;
    }

    /**
     * CDC/ETL 保存/启动前检查目标是否被 Flink SQL 独占声明占用。
     *
     * <p>声明是 Flink SQL 创建的治理约束；CDC/ETL 只读检查，不创建声明，也不改变它们之间
     * 的共享写确认、部分列确认与严格模式。
     */
    public void assertNoFlinkSqlTargetClaim(TaskSpecDocument document) {
        if (flinkSqlTargetClaims == null || document == null || document.routes().isEmpty()) {
            return;
        }
        flinkSqlTargetClaims.assertTargetsUnclaimed(document.sinkDatasourceId(),
                document.routes().stream().map(TableRouteSpec::sinkTable).distinct().toList());
    }

    List<String> conflictWarnings(TaskSpecDocument document, String excludeTaskId) {
        Map<String, List<String>> myTables = partialRoutesOf(document);
        if (myTables.isEmpty()) {
            return List.of();
        }
        Map<String, TaskRecord> tasksById = new LinkedHashMap<>();
        for (TaskRecord task : taskRepository.findAll()) {
            if (!task.id().equals(excludeTaskId)) {
                tasksById.put(task.id(), task);
            }
        }
        if (tasksById.isEmpty()) {
            return List.of();
        }
        List<String> warnings = new ArrayList<>();
        for (TaskVersionRecord version : taskRepository.findCurrentVersions()) {
            TaskRecord other = tasksById.get(version.taskId());
            if (other == null) {
                continue;
            }
            TaskSpecDocument otherDocument = readDocument(version);
            Map<String, List<String>> otherTables = partialRoutesOf(otherDocument);
            for (Map.Entry<String, List<String>> mine : myTables.entrySet()) {
                List<String> theirs = otherTables.get(mine.getKey());
                if (theirs == null) {
                    continue;
                }
                if (theirs.isEmpty() && mine.getValue().isEmpty()) {
                    continue; // 两边都是全列：既有"同表双写"限制，不在此提示
                }
                List<String> overlap = overlapColumns(mine.getValue(), theirs);
                if (overlap.isEmpty()) {
                    continue;
                }
                warnings.add("任务「" + other.name() + "」也在写 " + mine.getKey()
                        + "，重叠列：" + String.join(",", overlap)
                        + "；两个任务都会覆盖这些列（后到者赢），请确认是否刻意如此");
            }
        }
        return List.copyOf(warnings);
    }

    /**
     * 审计后缀：把"确认接受重叠写入"这个动作连同重叠清单一起留痕。
     *
     * <p>为什么必须落审计：这是一个人为放行的风险决定，事后要能回答
     * 「谁在什么时候、认可了和哪个任务在哪张表的哪些列上互相覆盖」。
     */
    /**
     * ETL 相关的审计片段（GL12：「打开需要 ADMIN + 审计」）。
     *
     * <p>为什么必须记：ETL 会改变**写入语义**（计算列、行过滤会删目标行）。事后追查
     * "谁在什么时候给这个任务开了 ETL、按哪一版规则、加了几列、有没有过滤条件"，
     * 只能靠审计；只记一个 TASK_UPDATE 等于没有信息。
     *
     * <p>不记表达式正文：审计是长期留存，正文属于任务快照（版本可追），
     * 这里只记足以定位的元信息。
     */
    private static String etlAuditSuffix(TaskSpecDocument document) {
        if (document == null || !document.etlEnabled()) {
            return ",etl=false";
        }
        int computed = 0;
        boolean hasFilter = false;
        for (TableRouteSpec route : document.routes()) {
            if (route.etl() == null || route.etl().isEmpty()) {
                continue;
            }
            computed += route.etl().computedColumns().size();
            hasFilter = hasFilter || route.etl().filter() != null;
        }
        return ",etl=true,rules=" + document.etlRulesVersion()
                + ",computedColumns=" + computed + ",filter=" + hasFilter;
    }

    private String sharedWriteAuditSuffix(TaskSpecDocument document, String excludeTaskId) {
        if (!document.sharedTableWriteAcknowledged()) {
            return "";
        }
        List<String> conflicts = conflictWarnings(document, excludeTaskId);
        return ",sharedWriteAcknowledged=true,overlaps=" + (conflicts.isEmpty() ? "none"
                : String.join(" | ", conflicts));
    }

    /** 路由 → 目标表 → 映射的目标列（空列表表示全列）。 */
    private static Map<String, List<String>> partialRoutesOf(TaskSpecDocument document) {
        Map<String, List<String>> tables = new LinkedHashMap<>();
        if (document == null) {
            return tables;
        }
        for (TableRouteSpec route : document.routes()) {
            tables.put(route.sinkTable(), route.columns().stream()
                    .map(ColumnMapping::sinkColumn)
                    .toList());
        }
        return tables;
    }

    /** 两组目标列的重叠部分（忽略大小写）；任一方为空列表表示"全部列"。 */
    private static List<String> overlapColumns(List<String> mine, List<String> theirs) {
        if (mine.isEmpty()) {
            return theirs.isEmpty() ? List.of() : theirs;
        }
        if (theirs.isEmpty()) {
            return mine;
        }
        Set<String> theirsLower = new LinkedHashSet<>();
        for (String column : theirs) {
            theirsLower.add(column.toLowerCase(Locale.ROOT));
        }
        List<String> overlap = new ArrayList<>();
        for (String column : mine) {
            if (theirsLower.contains(column.toLowerCase(Locale.ROOT))) {
                overlap.add(column);
            }
        }
        return overlap;
    }

    // ------------------------------------------------------------------ 校验

    private record Validated(
            TaskSpecDocument document,
            String yamlPreview,
            List<String> problems,
            DataSourceRecord source,
            DataSourceRecord sink) {
    }

    private Validated validate(SaveTaskRequest request, String excludeTaskId, String existingServerId, boolean checkNameUnique) {
        List<String> problems = new ArrayList<>();
        String name = request.name() == null ? "" : request.name().trim();
        if (checkNameUnique && taskRepository.existsByName(name, excludeTaskId)) {
            problems.add("任务名称已存在：" + name);
        }

        DataSourceRecord source = datasourceRepository.findById(request.sourceDatasourceId()).orElse(null);
        DataSourceRecord sink = datasourceRepository.findById(request.sinkDatasourceId()).orElse(null);

        if (source == null) {
            problems.add("源数据源不存在：" + request.sourceDatasourceId());
        } else {
            if (source.type() != DataSourceType.MYSQL) {
                problems.add("源数据源必须是 MySQL，当前为 " + source.type());
            }
            if (isBlank(source.database())) {
                problems.add("源数据源未配置库名，无法确定同步范围");
            }
            if (datasourceRepository.findSecret(source.id()).isEmpty()) {
                problems.add("源数据源尚未保存密码，无法提交任务");
            }
        }
        if (sink == null) {
            problems.add("目标数据源不存在：" + request.sinkDatasourceId());
        } else {
            if (sink.type() != DataSourceType.DORIS) {
                problems.add("目标数据源必须是 Doris，当前为 " + sink.type());
            }
            if (isBlank(sink.database())) {
                problems.add("目标数据源未配置库名，无法确定写入库");
            }
            if (datasourceRepository.findSecret(sink.id()).isEmpty()) {
                problems.add("目标数据源尚未保存密码，无法提交任务");
            }
        }

        List<TableRouteSpec> routes = new ArrayList<>();
        Set<String> seenSources = new HashSet<>();
        for (TableRouteRequest request0 : request.tables() == null ? List.<TableRouteRequest>of() : request.tables()) {
            String sourceTable = request0.sourceTable() == null ? "" : request0.sourceTable().trim();
            String sinkTable = request0.sinkTable() == null ? "" : request0.sinkTable().trim();

            if (!validQualifiedTable(sourceTable, "源表", problems)
                    || !validQualifiedTable(sinkTable, "目标表", problems)) {
                continue;
            }
            if (source != null && !isBlank(source.database()) && !sourceTable.startsWith(source.database() + ".")) {
                problems.add("源表必须属于源数据源库 " + source.database() + "：" + sourceTable);
            }
            if (sink != null && !isBlank(sink.database()) && !sinkTable.startsWith(sink.database() + ".")) {
                problems.add("目标表必须属于目标数据源库 " + sink.database() + "：" + sinkTable);
            }
            if (!seenSources.add(sourceTable)) {
                problems.add("源表重复配置：" + sourceTable);
            }

            List<ColumnMapping> columns = new ArrayList<>();
            Set<String> sourceColumns = new HashSet<>();
            Set<String> sinkColumns = new HashSet<>();
            for (ColumnMappingRequest columnRequest : request0.columns() == null
                    ? List.<ColumnMappingRequest>of() : request0.columns()) {
                String sourceColumn = columnRequest.sourceColumn() == null ? "" : columnRequest.sourceColumn().trim();
                String sinkColumn = columnRequest.sinkColumn() == null ? "" : columnRequest.sinkColumn().trim();
                boolean validSource = identifier(sourceColumn);
                boolean validSink = identifier(sinkColumn);
                if (!validSource) {
                    problems.add("源列名不合法：" + sourceColumn);
                }
                if (!validSink) {
                    problems.add("目标列名不合法：" + sinkColumn);
                }
                if (validSource && !sourceColumns.add(sourceColumn)) {
                    problems.add("源列重复（" + sourceTable + "）：" + sourceColumn);
                }
                if (validSink && !sinkColumns.add(sinkColumn)) {
                    problems.add("目标列重复（" + sourceTable + "）：" + sinkColumn);
                }
                if (validSource && validSink) {
                    columns.add(new ColumnMapping(sourceColumn, sinkColumn));
                }
            }
            EtlTableConfig etlConfig = null;
            if (request0.etl() != null) {
                etlConfig = toEtlConfig(request0.etl(), sourceTable, problems);
            }
            routes.add(new TableRouteSpec(sourceTable, sinkTable, columns, etlConfig));
        }

        // 批次 S：SQL 模式由服务端重新解析并派生 columns/computedColumns/filter；
        // 客户端提交的派生字段一律不采信。
        if (!routes.isEmpty()) {
            List<TableRouteSpec> resolvedRoutes = new ArrayList<>();
            for (TableRouteSpec route : routes) {
                if (route.etl() != null && route.etl().sqlMode()) {
                    if (etlSqlCompiler == null) {
                        problems.add("服务端未装配 SQL 编译器（EtlSqlCompiler），无法保存 SQL 模式配置");
                        resolvedRoutes.add(route);
                    } else {
                        com.dataark.server.task.etl.EtlSqlCompiler.Derivation derivation =
                                etlSqlCompiler.derive(request.sourceDatasourceId(), request.sinkDatasourceId(),
                                        route.sourceTable(), route.sinkTable(), route.etl());
                        derivation.problems().forEach(problem -> problems.add(problem.toMessage()));
                        resolvedRoutes.add(derivation.route());
                    }
                } else {
                    resolvedRoutes.add(route);
                }
            }
            routes = resolvedRoutes;
        }

        int parallelism = request.parallelism() == null ? DEFAULT_PARALLELISM : request.parallelism();
        // 2026-12-13：并行度 > 1 的增量断供**根因已修复**（所有集群统一注入作业级 checkpoint，
        // CDC 的快照分配器要等一次完成的 checkpoint 才放行 binlog split）。
        // 真机已验证 1/2/3/4（parallelism-matrix.py 6 组全过）。
        // 护栏仍然保留，但职责变了：从"挡住已知缺陷"变成"挡住未经验证的配置 + 控制 slot 占用"。
        if (parallelismGuard != null && parallelismGuard.enabled()
                && parallelism > parallelismGuard.maxAllowed()) {
            problems.add("并行度 " + parallelism + " 超过当前允许上限 " + parallelismGuard.maxAllowed()
                    + "：并行度直接决定 slot 占用，超过上限会挤压同集群其它任务。"
                    + "已真机验证的范围是 1~"
                    + com.dataark.server.task.run.ParallelismGuardProperties.VERIFIED_MAX_PARALLELISM
                    + "，请在该范围内取值，或由运维先按 tests/etl-g-gate/parallelism-matrix.py "
                    + "在隔离环境验证后调大 dataark.engine.max-sync-parallelism");
        }
        String behavior = isBlank(request.schemaChangeBehavior())
                ? DEFAULT_SCHEMA_BEHAVIOR : request.schemaChangeBehavior().trim();
        // 更新时 serverId 留空 = 保持原有分配（不能重新分配，否则每次编辑都会换区间）
        String requestedServerId = isBlank(request.serverId()) && !isBlank(existingServerId)
                ? existingServerId : request.serverId();
        String serverId = resolveServerId(excludeTaskId, name, requestedServerId, problems);
        String sequenceColumn = isBlank(request.sequenceColumn()) ? null : request.sequenceColumn().trim();
        if (sequenceColumn != null && !sequenceColumn.matches("[A-Za-z0-9_$]{1,64}")) {
            problems.add("sequenceColumn 只允许字母、数字、下划线、$，长度 1-64：" + sequenceColumn);
        }

        boolean partialColumnUpdate = Boolean.TRUE.equals(request.partialColumnUpdate());
        boolean sharedWriteAcknowledged = Boolean.TRUE.equals(request.sharedTableWriteAcknowledged());
        if (partialColumnUpdate && routes.stream().allMatch(route -> route.columns().isEmpty())) {
            // 全列直通时"部分列更新"没有意义：写的就是全部列
            problems.add("没有字段映射（全列直通）时不需要开启部分列更新");
        }
        if (partialColumnUpdate) {
            // 2026-12-11 首次发现：partial_columns=true 时源端 DELETE 不传播（静默错误）。
            // 2026-12-12 定位修复：把 __DORIS_DELETE_SIGN__ 加进 Stream Load 的 columns 白名单
            // + 下发 sink.ignore.update-before=false。
            // 2026-12-13 按授权原文 §五 **解除默认拒绝**：9 项条件全部真实通过
            // （回归矩阵 12/12 + 专项 2/2，见 ETL-G-GATE §GL5），因此不再要求
            // partialColumnDeleteAccepted=true —— 但仍必须让用户知道一条真实约束：
            // **删除是行级语义**，同一目标表被多个任务写入时，任一任务删键会带走整行。
            // 这条不阻塞保存（已验证的能力不该被"未验证"的旧护栏挡住），只做提示与日志留痕。
            log.info("启用部分列更新且允许删除传播（已验证能力）：task={}，行级删除语义需告知使用者", name);
        }
        if (partialColumnUpdate && routes.size() > 1) {
            // Stream Load 的 columns 头是作业级单值，多表各有不同列时无法表达
            problems.add("部分列更新目前只支持单表任务（多张表需要不同的 columns 头，作业级只能设一个）；"
                    + "请拆成多个任务，或改为全列同步");
        }

        boolean etlEnabled = Boolean.TRUE.equals(request.etlEnabled())
                || routes.stream().anyMatch(TableRouteSpec::hasEtl);
        if (etlEnabled) {
            // 服务端闸门：不能只靠前端隐藏入口（你的要求）
            etlGate.requireEnabled();
        }
        TaskSpecDocument document = new TaskSpecDocument(
                request.sourceDatasourceId(),
                request.sinkDatasourceId(),
                routes.stream().map(TableRouteSpec::sourceTable).distinct().toList(),
                routes,
                parallelism,
                behavior,
                serverId,
                sequenceColumn,
                partialColumnUpdate,
                sharedWriteAcknowledged,
                etlEnabled,
                TaskSpecDocument.CURRENT_ETL_RULES_VERSION,
                com.dataark.server.engine.cluster.ExecutionMode.of(request.executionMode()));

        // 同表写入重叠：未显式确认就拒绝保存（ADR-0047）。
        // 严格模式（dataark.task.allow-shared-write=false）下即使确认也拒绝，等于强制列级互斥。
        List<String> conflicts = document.routes().isEmpty()
                ? List.of()
                : conflictWarnings(document, excludeTaskId);
        if (!conflicts.isEmpty()) {
            if (!taskProperties.sharedWriteAllowed()) {
                problems.add("严格模式（dataark.task.allow-shared-write=false）不允许同表写入重叠："
                        + String.join("；", conflicts));
            } else if (!sharedWriteAcknowledged) {
                problems.add("存在同表写入重叠，请确认后再保存（勾选「我确认接受重叠写入」）："
                        + String.join("；", conflicts));
            }
            // 已确认且允许：保留为提示，不阻断
        }

        if (etlEnabled) {
            validateEtl(document, excludeTaskId, problems);
        }

        String yamlPreview = null;
        if (source != null && sink != null && !routes.isEmpty()) {
            try {
                TaskSpec spec = assembler.assemble(
                        name,
                        serverId,
                        document,
                        source,
                        sink,
                        TaskSpecAssembler.PREVIEW_PASSWORD,
                        TaskSpecAssembler.PREVIEW_PASSWORD,
                        // 预览不连源库（密码是占位符），只能给配置值/UTC；
                        // 真正提交时会从源库探测真实偏移，见 TaskRunService#resolveSourceTimeZone
                        engineProperties.sourceTimeZoneOrDefault());
                TaskSpecValidator.validate(spec);
                yamlPreview = FlinkCdcYamlGenerator.generateRedacted(spec);
            } catch (TaskSpecException e) {
                problems.addAll(e.problems());
            }
        }

        return new Validated(document, yamlPreview, List.copyOf(problems), source, sink);
    }

    /**
     * 请求 DTO → 持久化 ETL 配置。
     *
     * <p>{@code expressionText} **不从请求采信**：它是只读预览，由后端在渲染时重新生成，
     * 避免客户端塞入与实际 AST 不一致的文本、造成审计与界面误读。
     */
    private EtlTableConfig toEtlConfig(com.dataark.server.task.dto.EtlTableRequest request,
                                       String sourceTable, List<String> problems) {
        String mode = request.inputMode() == null || request.inputMode().isBlank()
                ? EtlTableConfig.MODE_BUILDER
                : request.inputMode().trim().toUpperCase(java.util.Locale.ROOT);
        int astVersion = request.expressionAstVersion() == null
                ? EtlTableConfig.CURRENT_EXPRESSION_AST_VERSION : request.expressionAstVersion();
        if (!EtlTableConfig.MODE_BUILDER.equals(mode) && !EtlTableConfig.MODE_SQL.equals(mode)) {
            problems.add("表 " + sourceTable + " 的输入模式不合法：" + request.inputMode()
                    + "（仅支持 BUILDER / SQL）");
            mode = EtlTableConfig.MODE_BUILDER;
        }
        if (EtlTableConfig.MODE_SQL.equals(mode)) {
            // SQL 模式接管该路由全部投影/计算列/过滤：忽略客户端同时提交的结构化定义
            return new EtlTableConfig(List.of(), null, astVersion,
                    EtlTableConfig.MODE_SQL, request.sqlText());
        }
        List<ComputedColumnSpec> computedColumns = new ArrayList<>();
        Set<String> sinkColumns = new HashSet<>();
        for (com.dataark.server.task.dto.ComputedColumnRequest column
                : request.computedColumns() == null
                ? List.<com.dataark.server.task.dto.ComputedColumnRequest>of() : request.computedColumns()) {
            String sinkColumn = column.sinkColumn() == null ? "" : column.sinkColumn().trim();
            if (!identifier(sinkColumn)) {
                problems.add("计算列的目标列名不合法（" + sourceTable + "）：" + sinkColumn);
                continue;
            }
            if (!sinkColumns.add(sinkColumn)) {
                problems.add("计算列目标列重复（" + sourceTable + "）：" + sinkColumn);
                continue;
            }
            if (column.expression() == null || column.expression().isNull()) {
                problems.add("计算列 " + sinkColumn + " 缺少 expression（AST JSON）");
                continue;
            }
            computedColumns.add(new ComputedColumnSpec(sinkColumn, column.expression(), null, column.comment()));
        }

        FilterSpec filter = null;
        if (request.filter() != null) {
            if (request.filter().expression() == null || request.filter().expression().isNull()) {
                problems.add("过滤条件缺少 expression（AST JSON）");
            } else {
                filter = new FilterSpec(request.filter().expression(), null);
            }
        }
        return new EtlTableConfig(computedColumns, filter, astVersion,
                EtlTableConfig.MODE_BUILDER, null);
    }

    /**
     * ETL 校验 + **Filter 变更护栏**。
     *
     * <p>护栏理由（你的决策 1）：ETL 的过滤条件变了，目标表里按旧规则写入、但新规则不再匹配的行
     * **不会被自动清理**；重新快照也不会删除它们。P2 没有差异清理能力，所以：
     * <ul>
     *   <li>不允许自动 TRUNCATE（本方法永远不删数据）；</li>
     *   <li>Filter 发生变化且目标表**已有数据**时，直接拒绝发布，并说明需要人工清理或等 P4；</li>
     *   <li>目标表为空时才允许改，因为没有残留可言。</li>
     * </ul>
     */
    private void validateEtl(TaskSpecDocument document, String existingTaskId, List<String> problems) {
        if (!document.etlEnabled()) {
            return;
        }
        if (etlGate == null || etlConfigValidator == null || metadataService == null) {
            problems.add("服务端未装配 ETL 校验能力（EtlGate/EtlConfigValidator/MetadataService），"
                    + "无法校验 ETL 配置，已拒绝保存");
            return;
        }
        List<TableRouteSpec> etlRoutes = document.routes().stream().filter(TableRouteSpec::hasEtl).toList();
        if (etlRoutes.isEmpty()) {
            problems.add("已启用 ETL 但没有任何表配置计算列或过滤条件");
            return;
        }
        com.dataark.server.task.etl.EtlConfigValidator.Result result =
                etlConfigValidator.validateAll(document.sourceDatasourceId(), document.sinkDatasourceId(),
                        document.routes());
        problems.addAll(result.problems());
        if (!result.ok()) {
            return;
        }
        // 计算列不得是键列（在目标表结构可读时检查）
        for (TableRouteSpec route : etlRoutes) {
            etlConfigValidator.checkNotKeyColumns(document.sinkDatasourceId(), route.sinkTable(),
                    route.etl().sinkColumnNames(), "表 " + route.sourceTable(), problems);
        }
        guardFilterOnSharedTable(document, existingTaskId, problems);
        guardFilterChange(document, existingTaskId, problems);
    }

    /**
     * 行过滤 + 共享目标表：**拒绝执行**（保存期提示、提交期硬拦）。
     *
     * <p>2026-12-11 真机实测（tests/etl-p2-engine/run-incremental.sh）：源端 UPDATE 让某行
     * **跨出**过滤条件时，目标表里那一行会被**删除**（不是保留旧值）。因此只要同一张目标表
     * 同时被两个任务写、且**任一侧**启用了行过滤，过滤侧的一次删除就可能带走对方维护的行。
     *
     * <p>判定不看列是否重叠：删除是整行的，与被删列是谁维护的无关。
     */
    private void guardFilterOnSharedTable(TaskSpecDocument document, String existingTaskId,
                                          List<String> problems) {
        problems.addAll(etlFilterConflicts(document, existingTaskId));
    }

    /**
     * 列出「行过滤 × 共享目标表」冲突（保存与提交共用同一判定）。
     *
     * @param excludeTaskId 保存当前任务时传自身 id（不与自己比）；提交时传 null 也可
     *                      （当前任务已在库中，靠 sinkTable+filter 判定不会自撞）
     */
    public List<String> etlFilterConflicts(TaskSpecDocument document, String excludeTaskId) {
        boolean mineFiltered = document.routes().stream()
                .anyMatch(route -> route.hasEtl() && route.etl().filter() != null);
        Map<String, TableRouteSpec> mine = new LinkedHashMap<>();
        document.routes().forEach(route -> mine.put(route.sinkTable(), route));
        if (mine.isEmpty()) {
            return List.of();
        }
        List<String> conflicts = new ArrayList<>();
        for (TaskVersionRecord version : taskRepository.findCurrentVersions()) {
            if (version.taskId().equals(excludeTaskId)) {
                continue;
            }
            TaskSpecDocument other;
            try {
                other = readDocument(version);
            } catch (RuntimeException e) {
                continue; // 旧快照解析不了时不阻断，交由其它门禁
            }
            boolean otherFiltered = other.routes().stream()
                    .anyMatch(route -> route.hasEtl() && route.etl().filter() != null);
            if (!mineFiltered && !otherFiltered) {
                continue; // 两边都没有过滤：不属于本规则，交给既有的重叠列检查
            }
            String otherName = taskRepository.findById(version.taskId())
                    .map(TaskRecord::name).orElse(version.taskId());
            for (TableRouteSpec route : other.routes()) {
                if (!mine.containsKey(route.sinkTable())) {
                    continue;
                }
                String side = mineFiltered ? "本任务" : "对方任务";
                conflicts.add("目标表 " + route.sinkTable() + " 同时被任务「" + otherName
                        + "」写入，且" + side + "启用了行过滤：过滤会让行跨出条件时删除目标行，"
                        + "可能连带删除对方维护的数据");
            }
        }
        return conflicts;
    }

    /**
     * 提交/恢复前的**权威闸门**：不满足 ETL 安全约束就不允许起作业。
     *
     * <p>为什么必须在提交期再查一次（而不是只在保存期）：保存与提交之间可能插入别的任务，
     * 或者两条保存并发通过（各自检查时对方还没落库）。提交是"真正占用资源"的动作，
     * 在这里判定才能保证**不会有一个不安全的作业真的跑起来**。
     *
     * @throws com.dataark.server.common.api.ApiException 409，文案说明冲突与出路
     */
    public void assertEtlSafeToLaunch(String taskId) {
        TaskSpecDocument document;
        try {
            document = currentDocument(taskId);
        } catch (RuntimeException e) {
            return; // 没有可用版本时由其它门禁处理
        }
        if (!document.etlEnabled()) {
            return;
        }
        List<String> conflicts = etlFilterConflicts(document, taskId);
        if (!conflicts.isEmpty()) {
            throw com.dataark.server.common.api.ApiException.conflict(
                    "拒绝提交：该任务启用了行过滤，但与其它任务共享目标表。"
                            + String.join("；", conflicts)
                            + "。请改用独占目标表，或关闭行过滤后再提交");
        }
    }

    /** Filter 变更护栏：目标表非空即拒绝（有残留风险）。 */
    private void guardFilterChange(TaskSpecDocument document, String existingTaskId, List<String> problems) {
        if (existingTaskId == null || existingTaskId.isBlank()) {
            return; // 新任务没有历史数据
        }
        TaskSpecDocument previous;
        try {
            previous = currentDocument(existingTaskId);
        } catch (RuntimeException e) {
            // 拿不到历史版本时不阻断保存（新任务/已被删除），交由版本机制保证不可变性
            return;
        }
        for (TableRouteSpec route : document.routes()) {
            String before = filterText(previous, route.sourceTable());
            String after = filterText(document, route.sourceTable());
            if (java.util.Objects.equals(before, after)) {
                continue;
            }
            long rows;
            try {
                rows = metadataService.countRows(document.sinkDatasourceId(), route.sinkTable());
            } catch (RuntimeException e) {
                problems.add("表 " + route.sourceTable() + " 的过滤条件发生变化，但无法读取目标表行数以判断残留风险：" + e.getMessage());
                continue;
            }
            if (rows > 0) {
                problems.add("表 " + route.sourceTable() + " 的过滤条件发生了变化（原：" + describeFilter(before)
                        + "，新：" + describeFilter(after) + "），而目标表 " + route.sinkTable()
                        + " 已有 " + rows + " 行。重新快照**不会**删除按旧规则写入、新规则已不匹配的行；"
                        + "本期不提供目标端差异清理能力，因此拒绝发布。请先人工清理目标表（平台不会自动 TRUNCATE），"
                        + "或等 P4 的核对与差异处理能力上线后再改过滤条件");
            }
        }
    }

    private static String filterText(TaskSpecDocument document, String sourceTable) {
        return document.routes().stream()
                .filter(route -> route.sourceTable().equals(sourceTable))
                .findFirst()
                .map(route -> route.etl() == null || route.etl().filter() == null
                        ? null : route.etl().filter().expression().toString())
                .orElse(null);
    }

    private static String describeFilter(String json) {
        return json == null ? "无" : "已配置";
    }

    private static boolean validQualifiedTable(String value, String label, List<String> problems) {
        try {
            SqlIdentifiers.requireQualifiedTable(value, label);
            return true;
        } catch (IllegalArgumentException e) {
            problems.add(e.getMessage());
            return false;
        }
    }

    private static boolean identifier(String value) {
        return value != null && value.matches("[A-Za-z0-9_$]{1,64}");
    }

    /**
     * 由任务名派生 server-id 区间：同一集群内多任务不冲突，且同任务重复创建结果稳定。
     * 生产环境应由 DBA 规划区间（T006 提供显式配置与冲突检测）。
     */
    static String deriveServerId(String name) {
        int base = SERVER_ID_BASE + Math.floorMod(name == null ? 0 : name.hashCode(), SERVER_ID_SLOTS) * SERVER_ID_STEP;
        return base + "-" + (base + SERVER_ID_SPAN);
    }

    /**
     * 解析 server-id（B06 的核心）。
     *
     * <p>规则：
     * <ol>
     *   <li>显式给出：校验格式 → 查占用（排除自己）→ 被占则报冲突（指明占用任务）；</li>
     *   <li>留空：按任务名派生一个起点，被占则按 {@link #SERVER_ID_STEP} 递增探测，直到找到空位；</li>
     *   <li>探测 1000 个区间仍无空位 → 明确报错，提示显式指定或清理旧任务。</li>
     * </ol>
     *
     * <p>注意：这里只做「尽力而为」的检查，**最终唯一性由数据库唯一索引保证**
     * （并发创建同名/同区间任务时，后者会插入失败）。
     *
     * <p>校验失败时把问题写进 {@code problems} 并返回一个占位值，让「一次报全部问题」的
     * 体验保持一致（其它问题不会被这个错误挡住）。
     */
    String resolveServerId(String taskId, String name, String requested, List<String> problems) {
        if (!isBlank(requested)) {
            String value = requested.trim();
            String formatProblem = checkServerIdFormat(value);
            if (formatProblem != null) {
                problems.add(formatProblem);
                return value;
            }
            var owner = taskRepository.findByServerId(value)
                    .filter(task -> taskId == null || !task.id().equals(taskId));
            if (owner.isPresent()) {
                problems.add("serverId " + value + " 已被任务「" + owner.get().name()
                        + "」占用，请换一个区间（可用 GET /api/v1/tasks/server-ids 查看占用情况）");
            }
            return value;
        }
        String candidate = deriveServerId(name);
        for (int attempt = 0; attempt < SERVER_ID_SLOTS; attempt++) {
            String value = attempt == 0 ? candidate : shiftServerId(candidate, attempt * SERVER_ID_STEP);
            if (!isServerIdTaken(value, taskId)) {
                return value;
            }
        }
        problems.add("server-id 区间已用尽（从 " + SERVER_ID_BASE + " 起共 " + SERVER_ID_SLOTS
                + " 个区间），请显式指定 serverId 或清理不再使用的任务");
        return candidate;
    }

    /** 格式校验：{@code 12345} 或 {@code 12345-12349}，数字在 MySQL 允许范围内。 */
    static String checkServerIdFormat(String value) {
        if (value == null || !value.matches(SERVER_ID_PATTERN)) {
            return "serverId 只允许「数字」或「数字-数字」，例如 5400-5404";
        }
        String[] parts = value.split("-");
        long start = parseServerIdNumber(parts[0]);
        long end = parts.length > 1 ? parseServerIdNumber(parts[1]) : start;
        if (start <= 0 || end <= 0 || start > SERVER_ID_MAX || end > SERVER_ID_MAX) {
            return "serverId 必须在 1-" + SERVER_ID_MAX + " 之间";
        }
        if (start > end) {
            return "serverId 区间起点不能大于终点：" + value;
        }
        return null;
    }

    private static long parseServerIdNumber(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String shiftServerId(String value, int delta) {
        String[] parts = value.split("-");
        long start = parseServerIdNumber(parts[0]) + delta;
        long end = parts.length > 1 ? parseServerIdNumber(parts[1]) + delta : start;
        // 超出上界回绕到起点，形成一个环形探测空间
        long span = (long) SERVER_ID_SLOTS * SERVER_ID_STEP;
        while (start > SERVER_ID_BASE + span) {
            start -= span;
            end -= span;
        }
        return end == start ? String.valueOf(start) : start + "-" + end;
    }

    private boolean isServerIdTaken(String serverId, String taskId) {
        return taskRepository.findByServerId(serverId)
                .filter(owner -> taskId == null || !owner.id().equals(taskId))
                .isPresent();
    }

    /** 已占用的 server-id 清单（界面提示与排障用）。 */
    public List<ServerIdAssignment> serverIdAssignments() {
        return taskRepository.findAll().stream()
                .filter(task -> !isBlank(task.serverId()))
                .map(task -> new ServerIdAssignment(task.id(), task.name(), task.serverId()))
                .toList();
    }

    /** server-id 占用信息。 */
    public record ServerIdAssignment(String taskId, String taskName, String serverId) {
    }

    // ------------------------------------------------------------------ 映射

    private TaskVersionRecord versionRecord(
            String taskId, int version, TaskSpecDocument document, String yamlPreview, Instant now) {
        String specJson = writeDocument(document);
        return new TaskVersionRecord(
                "tv_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                taskId,
                version,
                specJson,
                TaskRepository.checksumOf(specJson),
                yamlPreview,
                now,
                // 版本快照的 created_by 记真实操作者（B41）：界面上的「操作者」列一直存在，
                // 之前固定 system 等于对用户撒谎。
                ActorContext.current());
    }

    private String writeDocument(TaskSpecDocument document) {
        try {
            return objectMapper.writeValueAsString(document);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("任务快照序列化失败", e);
        }
    }

    private TaskSpecDocument readDocument(TaskVersionRecord record) {
        try {
            return objectMapper.readValue(record.specJson(), TaskSpecDocument.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("任务快照反序列化失败: v" + record.version(), e);
        }
    }

    /** 供运行服务复用：任务不存在即 404。 */
    public TaskRecord require(String id) {
        return requireTask(id);
    }

    /** 指定版本的任务快照：排队中的 run 必须按它入队时的版本提交，避免用到编辑后的新配置。 */
    public TaskSpecDocument documentOfVersion(String taskId, int version) {
        TaskVersionRecord record = taskRepository.findVersion(taskId, version)
                .orElseThrow(() -> ApiException.notFound("任务版本不存在: v" + version));
        return readDocument(record);
    }

    /**
     * 某版本的「口径出处」：是否 ETL、ETL 规则版本、快照 checksum。
     *
     * <p>用途：核对报告要能说清"这份结论依据的是哪一版口径"（P4 §2.4）。
     * 版本快照是**不可变**的，因此这里读到的值永远代表那一版，不会随任务被编辑而漂移。
     *
     * @param etlEnabled     该版本是否启用 ETL
     * @param etlRulesVersion ETL 规则版本（非 ETL 时为 0）
     * @param checksum        spec_json 的 SHA-256（用于判断"口径是否被改过"）
     */
    public record EtlProvenance(boolean etlEnabled, int etlRulesVersion, String checksum) {
    }

    /** 读某版本的口径出处；版本不存在时抛 404（与 {@link #documentOfVersion} 一致）。 */
    public EtlProvenance etlProvenance(String taskId, int version) {
        TaskVersionRecord record = taskRepository.findVersion(taskId, version)
                .orElseThrow(() -> ApiException.notFound("任务版本不存在: v" + version));
        TaskSpecDocument document = readDocument(record);
        return new EtlProvenance(document.etlEnabled(),
                document.etlEnabled() ? document.etlRulesVersion() : 0, record.checksum());
    }

    /** 当前版本的任务快照（不含凭据）。 */
    public TaskSpecDocument currentDocument(String id) {
        TaskRecord task = requireTask(id);
        TaskVersionRecord latest = taskRepository.findVersion(id, task.currentVersion())
                .orElseThrow(() -> ApiException.notFound("任务版本不存在: v" + task.currentVersion()));
        return readDocument(latest);
    }

    private TaskRecord requireTask(String id) {
        return taskRepository.findById(id).orElseThrow(() -> ApiException.notFound("任务不存在: " + id));
    }

    private TaskView toView(
            TaskRecord task, TaskVersionRecord latest, DataSourceRecord source, DataSourceRecord sink) {
        return toView(task, latest, source, sink, List.of());
    }

    private TaskView toView(
            TaskRecord task, TaskVersionRecord latest, DataSourceRecord source, DataSourceRecord sink,
            List<String> warnings) {
        TaskSpecDocument document = latest == null ? null : readDocument(latest);
        return new TaskView(
                task.id(),
                task.name(),
                task.description(),
                source == null ? null : new TaskView.DatasourceRef(
                        source.id(), source.name(), source.type().name(), source.database()),
                sink == null ? null : new TaskView.DatasourceRef(
                        sink.id(), sink.name(), sink.type().name(), sink.database()),
                task.status().name(),
                task.currentVersion(),
                task.parallelism(),
                task.schemaChangeBehavior(),
                task.serverId(),
                document == null ? null : document.sequenceColumn(),
                document != null && document.partialColumnUpdate(),
                document != null && document.sharedTableWriteAcknowledged(),
                document == null ? List.of() : document.routes(),
                warnings,
                latest == null ? null : latest.checksum(),
                task.createdAt(),
                task.updatedAt());
    }

    private TaskVersionView toVersionView(TaskVersionRecord record) {
        TaskSpecDocument document = readDocument(record);
        return new TaskVersionView(
                record.version(),
                record.checksum(),
                record.createdAt(),
                record.createdBy(),
                document.parallelism(),
                document.schemaChangeBehavior(),
                document.serverId(),
                document.sequenceColumn(),
                document.routes(),
                record.yamlPreview());
    }

    private static String blankToNull(String value) {
        return isBlank(value) ? null : value.trim();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    static Optional<String> nonBlank(String value) {
        return isBlank(value) ? Optional.empty() : Optional.of(value.trim());
    }
}
