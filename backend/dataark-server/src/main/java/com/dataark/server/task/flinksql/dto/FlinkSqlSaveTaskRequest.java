package com.dataark.server.task.flinksql.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * Flink SQL 任务保存请求（创建/更新）。
 *
 * <p>只接收用户可编辑的原始输入；规范化查询模型、脱敏预览、校验结论、结构指纹与
 * server-id 全部由服务端重新派生，客户端无法提交。
 */
public record FlinkSqlSaveTaskRequest(
        @NotBlank(message = "请填写任务名称") String name,
        String description,
        @NotBlank(message = "请选择源 MySQL 数据源") String sourceDatasourceId,
        @NotBlank(message = "请选择左表（FROM）") String leftTable,
        @NotBlank(message = "请选择右表（INNER JOIN）") String rightTable,
        @NotBlank(message = "请选择目标 Doris 数据源") String sinkDatasourceId,
        @NotBlank(message = "请选择目标表") String sinkTable,
        String sqlText) {
}
