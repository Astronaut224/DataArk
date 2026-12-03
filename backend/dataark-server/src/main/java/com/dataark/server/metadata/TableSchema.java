package com.dataark.server.metadata;

import java.util.List;

/**
 * 单表结构。
 *
 * @param database     库名（来自数据源配置，不接受请求方传入）
 * @param table        表名
 * @param tableType    表类型
 * @param tableComment 表注释
 * @param engine       存储引擎：MySQL 为 InnoDB 等，Doris 为 OLAP
 * @param columns      列定义
 * @param indexes      索引（MySQL）；Doris 为空列表
 * @param keyModel     Doris Key 模型；MySQL 为 {@code null}
 * @param ddl          建表语句原文（Doris 由 SHOW CREATE TABLE 获取；MySQL 为空）
 * @param truncated    是否因列数/索引数超过上限而被截断
 */
public record TableSchema(
        String database,
        String table,
        String tableType,
        String tableComment,
        String engine,
        List<ColumnInfo> columns,
        List<IndexInfo> indexes,
        DorisKeyModel keyModel,
        String ddl,
        boolean truncated) {
}
