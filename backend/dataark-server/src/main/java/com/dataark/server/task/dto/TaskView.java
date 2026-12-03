package com.dataark.server.task.dto;

import com.dataark.server.task.spec.TableRouteSpec;
import java.time.Instant;
import java.util.List;

/**
 * 任务视图（列表/详情）。
 *
 * @param currentVersion 当前版本号；历史版本见 {@code /versions}
 */
public record TaskView(
        String id,
        String name,
        String description,
        DatasourceRef source,
        DatasourceRef sink,
        String status,
        int currentVersion,
        int parallelism,
        String schemaChangeBehavior,
        String serverId,
        String sequenceColumn,
        boolean partialColumnUpdate,
        /** 是否已确认接受同表重叠写入（编辑时回显勾选状态） */
        boolean sharedTableWriteAcknowledged,
        List<TableRouteSpec> tables,
        /**
         * 保存/查询时发现的风险提示（当前只有「同表部分列写入重叠」）。
         *
         * <p>**不是错误**：任务已经保存成功，只是提醒用户两个任务会写同一批列。
         */
        List<String> warnings,
        String latestChecksum,
        Instant createdAt,
        Instant updatedAt) {

    /** 数据源摘要：只暴露 ID/名称/类型，不暴露主机与账号。 */
    public record DatasourceRef(String id, String name, String type, String database) {
    }
}
