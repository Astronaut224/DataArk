package com.dataark.engine.flinksql;

import java.util.List;

/**
 * 源表（MySQL）结构。
 *
 * @param database  数据源配置的库名
 * @param table     表名
 * @param columns   全部列（平台生成源 DDL 时使用全部列）
 * @param primaryKey 主键列（按主键内顺序）
 * @param uniqueKeys 唯一索引集合（每个索引内按列顺序；可以包含主键索引）
 * @param truncated 元数据是否被截断；截断时不能做完整性判断
 */
public record FlinkSqlSourceTable(
        String database,
        String table,
        List<FlinkSqlColumnSpec> columns,
        List<String> primaryKey,
        List<List<String>> uniqueKeys,
        boolean truncated) {
}
