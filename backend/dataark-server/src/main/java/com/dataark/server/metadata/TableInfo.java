package com.dataark.server.metadata;

/**
 * 表概要信息（只读，不含任何业务数据）。
 *
 * @param name          表名
 * @param type          BASE TABLE / VIEW
 * @param comment       表注释（可能为空）
 * @param estimatedRows 统计信息中的估算行数；Doris/MySQL 均可能为 {@code null} 或过期值
 */
public record TableInfo(String name, String type, String comment, Long estimatedRows) {
}
