package com.dataark.server.task.spec;

import java.util.List;

/**
 * 表级映射（持久化形态）。
 *
 * @param sourceTable 源表 {@code db.table}（库必须等于源数据源配置的库）
 * @param sinkTable   目标表 {@code db.table}（库必须等于目标数据源配置的库）
 * @param columns     字段映射；为空表示全列直通
 * @param etl         ETL 配置（计算列 + 过滤）；{@code null}/缺失 = 该表不做 ETL（旧任务默认）
 */
public record TableRouteSpec(String sourceTable, String sinkTable, List<ColumnMapping> columns,
                             EtlTableConfig etl) {

    public TableRouteSpec {
        columns = columns == null ? List.of() : List.copyOf(columns);
    }

    /** 兼容构造：旧快照没有 etl 字段。 */
    public TableRouteSpec(String sourceTable, String sinkTable, List<ColumnMapping> columns) {
        this(sourceTable, sinkTable, columns, null);
    }

    /** 是否存在列改名（未改名时无需生成 transform）。 */
    public boolean hasRenamedColumn() {
        return columns.stream().anyMatch(ColumnMapping::renamed);
    }

    /** 该表是否启用了 ETL。 */
    public boolean hasEtl() {
        return etl != null && !etl.isEmpty();
    }
}
