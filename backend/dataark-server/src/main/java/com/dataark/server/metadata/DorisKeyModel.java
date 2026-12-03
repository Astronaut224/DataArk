package com.dataark.server.metadata;

import java.util.List;

/**
 * Doris 表模型信息：由 {@code SHOW CREATE TABLE} 解析而来。
 *
 * <p>说明：Doris 没有 MySQL 意义上的二级索引，真正决定「更新/覆盖语义」的是 Key 模型。
 * UNIQUE KEY 表在缺少 Sequence Column 时可能因乱序写入而用旧值覆盖新值（见 PRD §4），
 * 因此必须在界面上明确展示模型类型与 Key 列。
 *
 * @param type                 UNIQUE / DUPLICATE / AGGREGATE
 * @param keyColumns           Key 列
 * @param distributionColumns  分桶列（HASH 分布）
 * @param buckets              分桶数量
 * @param replicationNum       副本数（来自 PROPERTIES，可为空）
 */
public record DorisKeyModel(
        String type,
        List<String> keyColumns,
        List<String> distributionColumns,
        Integer buckets,
        Integer replicationNum) {
}
