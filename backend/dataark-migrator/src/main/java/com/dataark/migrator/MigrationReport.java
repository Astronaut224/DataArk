package com.dataark.migrator;

import java.util.List;

/**
 * 迁移报告：Kettle 文件 → 载数方舟任务，哪部分能迁、哪部分不能、需要人工做什么。
 *
 * @param fileName    原始文件名
 * @param kettleName  Kettle 文件内部名称
 * @param kind        TRANSFORMATION / JOB
 * @param stepCount   步骤数
 * @param unsupported 不支持的步骤（含原因）；**为空才代表可全量迁移**
 * @param tables      可推断出的表映射（可能为空）
 * @param warnings    需要人工确认的点（不确定就写这里，不猜）
 */
public record MigrationReport(
        String fileName,
        String kettleName,
        String kind,
        int stepCount,
        List<StepReport> steps,
        List<TableMappingDraft> tables,
        List<String> warnings,
        TaskSpecDraft draft) {

    /** 单步结论。 */
    public record StepReport(String name, String type, boolean supported, String reason) {
    }

    /** 表映射草稿。 */
    public record TableMappingDraft(
            String sourceTable,
            String sinkTable,
            List<ColumnMappingDraft> columns,
            boolean needsManualFix) {
    }

    /** 列映射草稿。 */
    public record ColumnMappingDraft(String sourceColumn, String sinkColumn) {
    }

    /**
     * TaskSpec 草稿（**不是**已创建的任务）。
     *
     * @param sourceHostHint 从 Kettle 连接推断的源主机（用于让用户选对数据源）
     * @param tables         表映射
     * @param notes          必须让用户知道的注意事项
     */
    public record TaskSpecDraft(
            String sourceHostHint,
            String sourceDatabaseHint,
            String suggestedName,
            int parallelism,
            List<TableMappingDraft> tables,
            List<String> notes) {
    }

    /** 是否可全量自动迁移（没有任何不支持步骤、没有待人工修复的映射）。 */
    public boolean fullyAutomated() {
        boolean noUnsupported = steps.stream().allMatch(StepReport::supported);
        boolean noManual = tables.stream().noneMatch(TableMappingDraft::needsManualFix);
        return noUnsupported && noManual && !tables.isEmpty();
    }
}
