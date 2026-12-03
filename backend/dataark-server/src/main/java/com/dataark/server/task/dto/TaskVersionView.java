package com.dataark.server.task.dto;

import com.dataark.server.task.spec.TableRouteSpec;
import java.time.Instant;
import java.util.List;

/**
 * 任务版本视图。
 *
 * @param yamlPreview 脱敏的 pipeline YAML（密码为 ******），可用于排障与评审
 */
public record TaskVersionView(
        int version,
        String checksum,
        Instant createdAt,
        String createdBy,
        int parallelism,
        String schemaChangeBehavior,
        String serverId,
        String sequenceColumn,
        List<TableRouteSpec> tables,
        String yamlPreview) {
}
