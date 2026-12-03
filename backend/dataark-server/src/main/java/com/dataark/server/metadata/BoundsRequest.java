package com.dataark.server.metadata;

import jakarta.validation.constraints.NotBlank;

/**
 * 区间探测请求（只读）：{@code SELECT MIN(col), MAX(col)}。
 *
 * <p>表名/列名都经白名单校验，**不接受任意 SQL**。
 *
 * @param table  表名（裸名，库名取数据源配置）
 * @param column 列名（整型主键或时间列）
 */
public record BoundsRequest(
        @NotBlank(message = "表名不能为空") String table,
        @NotBlank(message = "列名不能为空") String column) {
}
