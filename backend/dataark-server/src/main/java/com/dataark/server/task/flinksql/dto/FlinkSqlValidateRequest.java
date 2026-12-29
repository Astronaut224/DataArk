package com.dataark.server.task.flinksql.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * Flink SQL 草稿校验请求（不落库、不提交作业）。
 *
 * <p>表名为数据源配置库下的表名（前端由元数据接口选择）；SQL 中的表可写
 * {@code 库.表}，但必须解析为同一数据源的两张表。
 */
public record FlinkSqlValidateRequest(
        @NotBlank(message = "请选择源 MySQL 数据源") String sourceDatasourceId,
        @NotBlank(message = "请选择左表（FROM）") String leftTable,
        @NotBlank(message = "请选择右表（INNER JOIN）") String rightTable,
        @NotBlank(message = "请选择目标 Doris 数据源") String sinkDatasourceId,
        @NotBlank(message = "请选择目标表") String sinkTable,
        String sqlText) {
}
