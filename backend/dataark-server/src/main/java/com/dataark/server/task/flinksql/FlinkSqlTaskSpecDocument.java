package com.dataark.server.task.flinksql;

import com.dataark.engine.flinksql.FlinkSqlQuery;

/**
 * 写入 {@code flink_sql_task_version.spec_json} 的完整快照。
 *
 * <p>不含任何凭据（密码、密钥），口令只在真正提交作业时读取数据源密文；
 * 查询模型是服务端重新解析/派生得到的执行真源，用户 SQL 原文只用于展示与审计。
 *
 * @param rulesVersion      产生该查询模型的规则版本（首期 1）
 * @param sourceDatabase    源数据源配置库名（展示/执行配置）
 * @param sinkDatabase      目标数据源配置库名
 * @param leftTable         左表名（规范化后）
 * @param rightTable        右表名
 * @param sinkTable         目标表名
 * @param leftServerId      左表 MySQL CDC server-id 区间
 * @param rightServerId     右表 MySQL CDC server-id 区间
 * @param labelPrefix       Doris sink label 前缀（确定性，不含凭据）
 * @param sqlText           用户 SQL 原文
 * @param queryModel        服务端派生并校验通过的规范化查询模型
 * @param previewSql        脱敏 SQL 预览
 * @param leftFingerprint   左表结构指纹
 * @param rightFingerprint  右表结构指纹
 * @param targetFingerprint 目标表结构指纹
 */
public record FlinkSqlTaskSpecDocument(
        int rulesVersion,
        String sourceDatasourceId,
        String sinkDatasourceId,
        String sourceDatabase,
        String sinkDatabase,
        String leftTable,
        String rightTable,
        String sinkTable,
        String leftServerId,
        String rightServerId,
        String labelPrefix,
        String sqlText,
        FlinkSqlQuery queryModel,
        String previewSql,
        String leftFingerprint,
        String rightFingerprint,
        String targetFingerprint) {
}
