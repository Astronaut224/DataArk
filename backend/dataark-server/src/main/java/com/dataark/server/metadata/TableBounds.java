package com.dataark.server.metadata;

/**
 * 单列的取值区间（MIN/MAX），用于补数与核对的「区间」快速填充。
 *
 * <p>为什么需要它：补数/核对的区间是**左闭右开**的，人工填 MAX 会漏掉最后一行，
 * 而查 MIN/MAX 又必须连库写 SQL。这里由平台代跑一次只读的
 * {@code SELECT MIN(col), MAX(col)}，并给出可直接使用的起止值。
 *
 * @param table          表名
 * @param column         列名
 * @param kind           {@code NUMBER} / {@code TIME} / {@code OTHER}（决定建议值的算法）
 * @param min            原始最小值（字符串，空表为 null）
 * @param max            原始最大值
 * @param suggestedStart 建议起始（含）
 * @param suggestedEnd   建议结束（**不含**，已按左闭右开 +1）
 * @param rowCount       行数估算（来自 information_schema，可能为 null）
 */
public record TableBounds(
        String table,
        String column,
        String kind,
        String min,
        String max,
        String suggestedStart,
        String suggestedEnd,
        Long rowCount) {
}
