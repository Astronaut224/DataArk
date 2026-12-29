package com.dataark.engine.flinksql;

/**
 * Flink SQL 草稿校验输入（不落库、不提交作业）。
 *
 * @param sqlText          用户原始 SELECT 文本（≤ 8000 字符）
 * @param left             FROM 表（左表）
 * @param right            INNER JOIN 表（右表）
 * @param target           人工预建的 Doris UNIQUE KEY 表
 * @param sourceDatasource 源 MySQL 数据源（展示信息）
 * @param sinkDatasource   目标 Doris 数据源（展示信息）
 * @param leftServerId     左表 server-id（T01 使用预览占位值）
 * @param rightServerId    右表 server-id（T01 使用预览占位值）
 * @param labelPrefix      Doris sink label 前缀（确定性的预览值）
 */
public record FlinkSqlDraftInput(
        String sqlText,
        FlinkSqlSourceTable left,
        FlinkSqlSourceTable right,
        FlinkSqlTargetTable target,
        FlinkSqlDatasource sourceDatasource,
        FlinkSqlDatasource sinkDatasource,
        String leftServerId,
        String rightServerId,
        String labelPrefix) {
}
