package com.dataark.server.task.spec;

import java.util.List;

/**
 * 表级映射（持久化形态）。
 *
 * @param sourceTable 源表 {@code db.table}（库必须等于源数据源配置的库）
 * @param sinkTable   目标表 {@code db.table}（库必须等于目标数据源配置的库）
 * @param columns     字段映射；为空表示全列直通
 */
public record TableRouteSpec(String sourceTable, String sinkTable, List<ColumnMapping> columns) {

    public TableRouteSpec {
        columns = columns == null ? List.of() : List.copyOf(columns);
    }

    /** 是否存在列改名（未改名时无需生成 transform）。 */
    public boolean hasRenamedColumn() {
        return columns.stream().anyMatch(ColumnMapping::renamed);
    }
}
