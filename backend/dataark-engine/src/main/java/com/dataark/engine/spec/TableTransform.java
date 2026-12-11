package com.dataark.engine.spec;

import java.util.List;

/**
 * 单表的列投影与行过滤（Flink CDC 3.x {@code transform}）。
 *
 * <p>P2 扩展：在原有「列映射」之外增加**计算列**与**行过滤**。
 * 旧调用方继续用两参构造器，行为与扩展前完全一致（{@code computedColumns} 为空、{@code filter} 为 null 时，
 * 生成的 YAML 与 P2 之前逐字节相同）。
 *
 * <p>执行顺序（P0 实测，见 ETL-PLAN §6.13.4）：**projection 先对每一行求值，filter 在其后**。
 * 因此表达式必须对全表所有行可计算，不能靠过滤条件规避空值/除零。
 *
 * @param sourceTable     源表，{@code db.table}
 * @param columns         需要同步的列；顺序即 projection 顺序
 * @param computedColumns 计算列（追加在列映射之后）；为空表示没有计算列
 * @param filter          行过滤表达式（CDC 文本）；{@code null}/空表示不过滤
 */
public record TableTransform(String sourceTable,
                             List<ColumnProjection> columns,
                             List<ComputedColumn> computedColumns,
                             String filter) {

    public TableTransform {
        columns = columns == null ? List.of() : List.copyOf(columns);
        computedColumns = computedColumns == null ? List.of() : List.copyOf(computedColumns);
        filter = filter == null || filter.isBlank() ? null : filter;
    }

    /** 兼容构造：只有列映射（P2 之前的全部调用点）。 */
    public TableTransform(String sourceTable, List<ColumnProjection> columns) {
        this(sourceTable, columns, List.of(), null);
    }

    /** 是否存在列改名（未改名且无计算列时无需 transform）。 */
    public boolean hasRenamedColumn() {
        return columns != null && columns.stream().anyMatch(ColumnProjection::renamed);
    }

    /** 该表是否启用了 ETL 能力（计算列或过滤）。 */
    public boolean hasEtl() {
        return !computedColumns.isEmpty() || filter != null;
    }

    /** projection 里出现的全部目标列名（用于重复列校验）。 */
    public List<String> sinkColumnNames() {
        List<String> names = new java.util.ArrayList<>(columns.size() + computedColumns.size());
        columns.forEach(column -> names.add(column.sinkColumn()));
        computedColumns.forEach(column -> names.add(column.sinkColumn()));
        return names;
    }
}
