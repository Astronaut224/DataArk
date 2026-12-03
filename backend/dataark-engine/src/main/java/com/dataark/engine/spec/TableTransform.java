package com.dataark.engine.spec;

import java.util.List;

/**
 * 单表的列投影（Flink CDC 3.x {@code transform.projection}）。
 *
 * @param sourceTable 源表，{@code db.table}
 * @param columns     需要同步的列；顺序即 projection 顺序，目标表列名以 {@code sinkColumn} 为准
 */
public record TableTransform(String sourceTable, List<ColumnProjection> columns) {

    /** 是否存在列改名（未改名时无需 transform，保持直通更简单）。 */
    public boolean hasRenamedColumn() {
        return columns != null && columns.stream().anyMatch(ColumnProjection::renamed);
    }
}
