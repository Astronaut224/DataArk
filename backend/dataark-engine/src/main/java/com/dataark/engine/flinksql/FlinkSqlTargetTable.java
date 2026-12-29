package com.dataark.engine.flinksql;

import java.util.List;

/**
 * 目标表（Doris）结构。
 *
 * @param database         数据源配置的库名
 * @param table            表名
 * @param keyModelType     Doris Key 模型（首期必须是 UNIQUE）
 * @param uniqueKeyColumns Doris Unique Key 列（按 Key 内顺序）
 * @param columns          全部列（按元数据顺序）
 * @param truncated        元数据是否被截断
 */
public record FlinkSqlTargetTable(
        String database,
        String table,
        String keyModelType,
        List<String> uniqueKeyColumns,
        List<FlinkSqlColumnSpec> columns,
        boolean truncated) {
}
