package com.dataark.engine.spec;

/**
 * 表级路由：源库表 → 目标库表（Flink CDC {@code route} 段）。
 *
 * @param sourceTable 源表，{@code db.table}
 * @param sinkTable   目标表，{@code db.table}；Doris 侧必须显式带库名
 */
public record TableRoute(String sourceTable, String sinkTable) {
}
