package com.dataark.server.task.flinksql;

/**
 * Flink SQL 目标写入声明身份：目标 Doris 数据源 + 库.表。
 *
 * <p>库.表使用与渲染/冲突提示相同的规范化字符串，避免同一目标因“库名 + 表名”与
 * “已带库名的表名”两种写法被当成两个目标。
 */
public record FlinkSqlTargetIdentity(String sinkDatasourceId, String qualifiedTable) {

    public FlinkSqlTargetIdentity {
        if (sinkDatasourceId == null || sinkDatasourceId.isBlank()) {
            throw new IllegalArgumentException("目标数据源不能为空");
        }
        if (qualifiedTable == null || qualifiedTable.isBlank()) {
            throw new IllegalArgumentException("目标表不能为空");
        }
    }

    public static FlinkSqlTargetIdentity of(FlinkSqlTaskSpecDocument spec) {
        return new FlinkSqlTargetIdentity(spec.sinkDatasourceId(),
                FlinkSqlTaskService.qualifiedTarget(spec));
    }
}
