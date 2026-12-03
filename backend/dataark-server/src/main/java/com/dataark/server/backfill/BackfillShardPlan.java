package com.dataark.server.backfill;

/**
 * 一个分片的执行计划。
 *
 * @param index     分片序号（0 起，决定 Doris Stream Load label）
 * @param predicate 仅由平台生成的安全 WHERE 片段（白名单列 + 字面量），不含任何用户拼接
 */
public record BackfillShardPlan(int index, String predicate) {
}
