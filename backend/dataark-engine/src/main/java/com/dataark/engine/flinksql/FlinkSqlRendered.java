package com.dataark.engine.flinksql;

import java.util.List;

/**
 * 渲染结果：语句列表用于 L4；预览 SQL 用分号连接，口令始终为掩码。
 */
public record FlinkSqlRendered(List<String> statements, String previewSql) {
}
