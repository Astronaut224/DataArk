package com.dataark.server.migration;

import java.time.Instant;

/**
 * 一次迁移解析记录。
 *
 * @param kind        TRANSFORMATION / JOB / ZIP（压缩包整体）
 * @param migratable  是否存在可自动迁移的表链路
 * @param unsupported 不支持的步骤数（>0 表示必须人工介入）
 */
public record MigrationRecord(
        String id,
        String fileName,
        long fileSize,
        String kind,
        String kettleName,
        int stepCount,
        boolean migratable,
        int unsupported,
        String reportJson,
        String draftJson,
        Instant createdAt) {
}
