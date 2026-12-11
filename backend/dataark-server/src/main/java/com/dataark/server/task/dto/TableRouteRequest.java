package com.dataark.server.task.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.util.List;

/**
 * 单表映射请求。
 *
 * @param sourceTable 源表 {@code db.table}
 * @param sinkTable   目标表 {@code db.table}
 * @param columns     字段映射（可空 = 全列直通）
 * @param etl         ETL 配置（计算列 + 过滤）；为空表示该表不做 ETL
 */
public record TableRouteRequest(
        @NotBlank(message = "源表不能为空") String sourceTable,
        @NotBlank(message = "目标表不能为空") String sinkTable,
        @Valid List<ColumnMappingRequest> columns,
        @Valid EtlTableRequest etl) {

    /** 兼容构造：不带 ETL 配置（旧客户端）。 */
    public TableRouteRequest(String sourceTable, String sinkTable, List<ColumnMappingRequest> columns) {
        this(sourceTable, sinkTable, columns, null);
    }
}
