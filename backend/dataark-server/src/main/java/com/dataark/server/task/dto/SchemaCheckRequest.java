package com.dataark.server.task.dto;

import com.dataark.server.task.compat.SchemaCompatibility;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import java.util.List;

/**
 * 建任务前的结构体检请求（只读，不落库）。
 *
 * <p>只传数据源 ID 与表名，**不接受连接串/密码**；库名一律取数据源配置，
 * 避免被当成任意 SQL 执行通道。
 *
 * @param sourceDatasourceId MySQL 数据源
 * @param sinkDatasourceId   Doris 数据源
 * @param tables             待检查的表与列映射
 */
public record SchemaCheckRequest(
        @NotBlank(message = "源数据源不能为空") String sourceDatasourceId,
        @NotBlank(message = "目标数据源不能为空") String sinkDatasourceId,
        @NotEmpty(message = "至少选择一张表") @Valid List<TableCheck> tables) {

    /**
     * @param sourceTable 源表（{@code db.table} 或裸表名）
     * @param sinkTable   目标表（同上）
     * @param columns     列映射；为空表示按同名全列比对
     */
    public record TableCheck(
            @NotBlank(message = "源表不能为空") String sourceTable,
            @NotBlank(message = "目标表不能为空") String sinkTable,
            List<SchemaCompatibility.ColumnPair> columns) {
    }
}
