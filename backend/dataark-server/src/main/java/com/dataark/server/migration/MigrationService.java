package com.dataark.server.migration;

import com.dataark.migrator.KettleArchive;
import com.dataark.migrator.KettleException;
import com.dataark.migrator.KettleParser;
import com.dataark.migrator.MigrationAnalyzer;
import com.dataark.migrator.MigrationReport;
import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.audit.AuditLogRepository;
import com.dataark.server.migration.dto.MigrationView;
import com.dataark.server.migration.dto.UpdateDraftRequest;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import org.springframework.transaction.annotation.Transactional;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

/**
 * Kettle 迁移服务：接收上传 → 只读解析 → 生成报告与草稿 → 留痕。
 *
 * <p>安全边界（AGENTS.md 红线）都在 {@code dataark-migrator} 模块内部实现与测试：
 * <ul>
 *   <li>XML 禁用 DOCTYPE/外部实体（防 XXE/SSRF）；</li>
 *   <li>ZIP 校验条目名与体积、只读进内存（防 Zip Slip/炸弹/嵌套）；</li>
 *   <li>**不执行**任何 SQL/脚本/命令：解析器模型里根本没有这些字段。</li>
 * </ul>
 *
 * <p>这里额外做三件事：
 * <ol>
 *   <li>扩展名白名单（.kjb/.ktr/.zip），其它一律拒绝并说明；</li>
 *   <li>把解析期的 {@link KettleException} 翻译成 400 + 可读原因（区分「不安全」与「格式不对」）；</li>
 *   <li>压缩包里多个文件时逐个解析，报告合并成一个列表（不静默丢弃任何一个）。</li>
 * </ol>
 */
@Service
public class MigrationService {

    private static final Logger log = LoggerFactory.getLogger(MigrationService.class);

    private final MigrationRepository repository;
    private final AuditLogRepository auditLogRepository;
    private final ObjectMapper objectMapper;

    public MigrationService(
            MigrationRepository repository,
            AuditLogRepository auditLogRepository,
            ObjectMapper objectMapper) {
        this.repository = repository;
        this.auditLogRepository = auditLogRepository;
        this.objectMapper = objectMapper;
    }

    /** 上传并解析。返回本次产生的（可能有多个）迁移记录。 */
    public List<MigrationView> upload(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw ApiException.badRequest("上传文件为空");
        }
        String fileName = file.getOriginalFilename() == null ? "unnamed" : file.getOriginalFilename();
        String lower = fileName.toLowerCase(Locale.ROOT);
        byte[] content;
        try {
            content = file.getBytes();
        } catch (java.io.IOException e) {
            throw ApiException.badRequest("读取上传文件失败：" + e.getMessage());
        }

        if (lower.endsWith(".kjb") || lower.endsWith(".ktr")) {
            return List.of(single(fileName, content));
        }
        if (lower.endsWith(".zip")) {
            return zip(fileName, content);
        }
        throw ApiException.badRequest("只接受 .kjb / .ktr / .zip 文件（收到：" + fileName + "）");
    }

    private MigrationView single(String fileName, byte[] content) {
        MigrationReport report = analyze(fileName, content);
        return persist(fileName, content.length, "TRANSFORMATION".equals(report.kind())
                ? "TRANSFORMATION" : "JOB", report, null);
    }

    private List<MigrationView> zip(String fileName, byte[] content) {
        Map<String, byte[]> entries;
        try {
            entries = KettleArchive.read(content);
        } catch (KettleException e) {
            throw translate(e);
        }
        List<MigrationView> views = new ArrayList<>();
        for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
            try {
                MigrationReport report = analyze(entry.getKey(), entry.getValue());
                views.add(persist(entry.getKey(), entry.getValue().length, "ZIP", report, fileName));
            } catch (KettleException e) {
                // 包内某个文件坏了：其它文件继续解析，但把失败项作为一条「不可迁移」记录留痕，
                // 而不是让整包失败或在报告里悄悄少一项
                log.warn("压缩包内文件解析失败 entry={} reason={}", entry.getKey(), e.getMessage());
                views.add(recordFailure(entry.getKey(), entry.getValue().length, "ZIP", fileName, e));
            }
        }
        if (views.isEmpty()) {
            throw ApiException.badRequest("压缩包里没有可解析的 .kjb/.ktr");
        }
        auditLogRepository.record("MIGRATION_UPLOAD_ZIP", "migration", fileName,
                "entries=" + entries.size() + ",results=" + views.size());
        return views;
    }

    private MigrationReport analyze(String fileName, byte[] content) {
        try {
            return MigrationAnalyzer.analyze(fileName, KettleParser.parse(content, fileName));
        } catch (KettleException e) {
            throw translate(e);
        }
    }

    /** 解析异常 → API 异常：不安全输入与格式错误要区分，便于前端提示。 */
    private ApiException translate(KettleException e) {
        String prefix = switch (e.code()) {
            case "INSECURE_INPUT" -> "文件未通过安全检查：";
            case "TOO_LARGE" -> "文件超出限制：";
            case "UNSUPPORTED_FILE" -> "";
            default -> "文件解析失败：";
        };
        return ApiException.badRequest(prefix + e.getMessage());
    }

    private MigrationView persist(String fileName, long size, String kind,
                                  MigrationReport report, String archiveName) {
        String id = "mig_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        Instant now = Instant.now();
        String reportJson = writeJson(report);
        String draftJson = report.draft() == null ? null : writeJson(report.draft());
        int unsupported = (int) report.steps().stream().filter(step -> !step.supported()).count();

        MigrationRecord record = new MigrationRecord(
                id, fileName, size, kind, report.kettleName(), report.stepCount(),
                report.fullyAutomated(), unsupported, reportJson, draftJson, now);
        repository.insert(record);
        auditLogRepository.record("MIGRATION_UPLOAD", "migration", id,
                "file=" + fileName + ",kind=" + kind + ",unsupported=" + unsupported
                        + ",migratable=" + report.fullyAutomated());
        return toView(record);
    }

    private MigrationView recordFailure(String fileName, long size, String kind,
                                        String archiveName, KettleException e) {
        String id = "mig_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        Instant now = Instant.now();
        MigrationReport report = new MigrationReport(
                fileName, archiveName, "TRANSFORMATION", 0,
                List.of(), List.of(),
                List.of("该文件解析失败：" + e.getMessage()),
                null);
        MigrationRecord record = new MigrationRecord(
                id, fileName, size, kind, archiveName, 0, false, 1,
                writeJson(report), null, now);
        repository.insert(record);
        return toView(record);
    }

    public List<MigrationView> list(int limit) {
        int capped = Math.max(1, Math.min(limit, 200));
        return repository.findAll(capped).stream().map(this::toView).toList();
    }

    /**
     * 用人工修正后的表映射重算草稿（V0.3.0）。
     *
     * <p>三条规则：
     * <ol>
     *   <li><b>整体替换 tables</b>，不做增量合并——"改了一半"的语义太难解释；</li>
     *   <li><b>重算 needsManualFix</b>：目标表为空或没有任何列映射即仍需人工处理；</li>
     *   <li><b>report 保持不变</b>：原始解析结果是事实记录，人工修改只影响草稿。</li>
     * </ol>
     *
     * <p>可自动迁移（migratable）在此重算：不存在不支持的步骤、没有待修映射、且至少一张表。
     */
    @Transactional
    public MigrationView updateDraft(String id, UpdateDraftRequest request) {
        MigrationRecord record = repository.findById(id)
                .orElseThrow(() -> ApiException.notFound("迁移记录不存在: " + id));

        ObjectNode draft = draftOf(record);
        ArrayNode tables = draft.putArray("tables");
        for (UpdateDraftRequest.TableMappingInput input : request.tables()) {
            String sinkTable = trim(input.sinkTable());
            ObjectNode table = tables.addObject();
            table.put("sourceTable", trim(input.sourceTable()));
            table.put("sinkTable", sinkTable);
            ArrayNode columns = table.putArray("columns");
            int columnCount = 0;
            for (UpdateDraftRequest.ColumnMappingInput column : input.columns() == null
                    ? java.util.List.<UpdateDraftRequest.ColumnMappingInput>of()
                    : input.columns()) {
                String sourceColumn = trim(column.sourceColumn());
                String sinkColumn = trim(column.sinkColumn());
                if (sourceColumn.isEmpty() && sinkColumn.isEmpty()) {
                    continue;
                }
                columns.addObject()
                        .put("sourceColumn", sourceColumn)
                        .put("sinkColumn", sinkColumn.isEmpty() ? sourceColumn : sinkColumn);
                columnCount++;
            }
            // 目标表没填或一列都没映射 → 仍然需要人工处理
            table.put("needsManualFix", sinkTable.isEmpty() || columnCount == 0);
        }

        boolean migratable = record.unsupported() == 0
                && !draft.get("tables").isEmpty()
                && !hasManualFix(draft.get("tables"));

        repository.updateDraft(id, writeJson(draft), migratable);
        auditLogRepository.record("MIGRATION_DRAFT_UPDATE", "migration", id,
                "tables=" + draft.get("tables").size());

        return repository.findById(id).map(this::toView).orElseThrow();
    }

    /** 取现有草稿；没有草稿时用空壳重建（保证接口对"解析失败"的记录也能给出结构化错误）。 */
    private ObjectNode draftOf(MigrationRecord record) {
        if (record.draftJson() != null) {
            JsonNode node = readJson(record.draftJson());
            if (node instanceof ObjectNode objectNode) {
                return objectNode;
            }
        }
        throw ApiException.badRequest("该迁移记录没有可编辑的草稿（原始文件解析失败）");
    }

    private boolean hasManualFix(JsonNode tables) {
        for (JsonNode table : tables) {
            if (!table.path("needsManualFix").asBoolean(false)) {
                continue;
            }
            return true;
        }
        return false;
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    public MigrationView get(String id) {
        return repository.findById(id)
                .map(this::toView)
                .orElseThrow(() -> ApiException.notFound("迁移记录不存在: " + id));
    }

    private MigrationView toView(MigrationRecord record) {
        return new MigrationView(
                record.id(), record.fileName(), record.fileSize(), record.kind(), record.kettleName(),
                record.stepCount(), record.migratable(), record.unsupported(),
                readJson(record.reportJson()),
                record.draftJson() == null ? null : readJson(record.draftJson()),
                record.createdAt());
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("序列化迁移报告失败：" + e.getMessage(), e);
        }
    }

    private JsonNode readJson(String value) {
        try {
            return objectMapper.readTree(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("读取迁移报告失败：" + e.getMessage(), e);
        }
    }
}
