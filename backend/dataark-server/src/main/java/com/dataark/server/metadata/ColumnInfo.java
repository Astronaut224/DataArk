package com.dataark.server.metadata;

/**
 * 列信息。
 *
 * @param name         列名
 * @param dataType     带长度/精度的类型（如 {@code varchar(64)}）
 * @param nullable     是否允许 NULL
 * @param defaultValue 默认值（可能为空）
 * @param columnKey    索引角色（PRI / UNI / MUL；Doris 通常为空，键信息见 {@link DorisKeyModel}）
 * @param comment      列注释
 * @param position     列序号（从 1 开始）
 */
public record ColumnInfo(
        String name,
        String dataType,
        boolean nullable,
        String defaultValue,
        String columnKey,
        String comment,
        int position) {
}
