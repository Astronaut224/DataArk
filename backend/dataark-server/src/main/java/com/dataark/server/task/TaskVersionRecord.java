package com.dataark.server.task;

import java.time.Instant;

/**
 * 任务版本快照（不可变）。
 *
 * @param specJson    快照 JSON（不含任何凭据）
 * @param checksum    specJson 的 SHA-256，用于审计与重复判断
 * @param yamlPreview 脱敏后的 pipeline YAML（密码为 ******），便于界面查看与排障
 */
public record TaskVersionRecord(
        String id,
        String taskId,
        int version,
        String specJson,
        String checksum,
        String yamlPreview,
        Instant createdAt,
        String createdBy) {
}
