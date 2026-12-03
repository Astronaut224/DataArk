package com.dataark.server.migration.dto;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;

/**
 * 迁移记录视图。
 *
 * @param report 解析报告（步骤支持情况、表映射、待人工确认项）
 * @param draft  TaskSpec 草稿（**不是**已创建的任务；用户确认后走正常建任务流程）
 */
public record MigrationView(
        String id,
        String fileName,
        long fileSize,
        String kind,
        String kettleName,
        int stepCount,
        boolean migratable,
        int unsupported,
        JsonNode report,
        JsonNode draft,
        Instant createdAt) {
}
