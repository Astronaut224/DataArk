package com.dataark.server.metadata;

import java.util.List;

/**
 * Doris 表模型信息：由 {@code SHOW CREATE TABLE} 解析而来。
 *
 * <p>说明：Doris 没有 MySQL 意义上的二级索引，真正决定「更新/覆盖语义」的是 Key 模型。
 * UNIQUE KEY 表在缺少 Sequence Column 时可能因乱序写入而用旧值覆盖新值（见 PRD §4），
 * 因此必须在界面上明确展示模型类型与 Key 列。
 *
 * <p><b>merge-on-write 与删除行数（B68，2026-12-08 实测 Doris 3.1.4）</b>：
 * Doris 的 {@code DELETE} 在两种表上会**真的删掉行却返回 0 影响行数**——
 * <ul>
 *   <li>{@code enable_unique_key_merge_on_write=false}（非 MoW）；</li>
 *   <li>{@code enable_mow_light_delete=true}（MoW + 轻量删除）。</li>
 * </ul>
 * 平台用它统计「修复删了几行」，所以这两个标记不是展示用的细节，而是行数口径的前提。
 *
 * @param type                 UNIQUE / DUPLICATE / AGGREGATE
 * @param keyColumns           Key 列
 * @param distributionColumns  分桶列（HASH 分布）
 * @param buckets              分桶数量
 * @param replicationNum       副本数（来自 PROPERTIES，可为空）
 * @param mergeOnWrite         {@code enable_unique_key_merge_on_write}；解析不到为 {@code null}（未知，不是 false）
 * @param mowLightDelete       {@code enable_mow_light_delete}；解析不到为 {@code null}
 */
public record DorisKeyModel(
        String type,
        List<String> keyColumns,
        List<String> distributionColumns,
        Integer buckets,
        Integer replicationNum,
        Boolean mergeOnWrite,
        Boolean mowLightDelete) {

    /**
     * 删除的「影响行数」是否可信，即能否直接用 {@code Statement.executeUpdate} 的返回值当删除行数。
     *
     * <p>只有「明确是 MoW 且没开 light delete」才可信。
     * <b>未知按不可信处理</b>：调用方会改用「删除前匹配行数」计数，代价是一条 SELECT，
     * 换来的是数字不会假。宁可多查一次，也不要写一个假的行数进审计。
     */
    public boolean deleteAffectedRowsReliable() {
        return Boolean.TRUE.equals(mergeOnWrite) && !Boolean.TRUE.equals(mowLightDelete);
    }

    /**
     * 能否**确定**该表的删除影响行数不可信（用于建表体检告警）。
     *
     * <p>与 {@link #deleteAffectedRowsReliable()} 的区别：未知（{@code null}）不算「确定不可信」，
     * 否则老版本 Doris 或解析不到属性的表会一片告警，把真问题淹掉。
     */
    public boolean deleteCountKnownUnreliable() {
        return Boolean.FALSE.equals(mergeOnWrite) || Boolean.TRUE.equals(mowLightDelete);
    }
}
