package com.dataark.engine.spec;

/**
 * 单列映射：源列 → 目标列。
 *
 * <p>不相等即视为「列改名」，引擎会生成 {@code transform.projection} 中的 {@code source AS sink}。
 */
public record ColumnProjection(String sourceColumn, String sinkColumn) {

    public boolean renamed() {
        return !sourceColumn.equals(sinkColumn);
    }
}
