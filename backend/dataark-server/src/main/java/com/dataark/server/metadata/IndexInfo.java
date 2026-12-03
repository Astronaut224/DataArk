package com.dataark.server.metadata;

import java.util.List;

/**
 * 索引信息（MySQL 有；Doris 使用 Key 模型，见 {@link DorisKeyModel}）。
 *
 * @param name    索引名
 * @param unique  是否唯一
 * @param columns 索引列（按索引内顺序）
 */
public record IndexInfo(String name, boolean unique, List<String> columns) {
}
