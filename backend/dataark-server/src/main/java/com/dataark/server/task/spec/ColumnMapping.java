package com.dataark.server.task.spec;

/**
 * 单列映射（持久化形态）：源列 → 目标列。
 */
public record ColumnMapping(String sourceColumn, String sinkColumn) {

    public boolean renamed() {
        return !sourceColumn.equals(sinkColumn);
    }
}
