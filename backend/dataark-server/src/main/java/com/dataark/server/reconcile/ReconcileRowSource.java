package com.dataark.server.reconcile;

import com.dataark.server.datasource.DataSourceRecord;
import java.util.List;

/**
 * 核对用的一侧数据源（源端 MySQL / 目标端 Doris 都通过 MySQL 协议 JDBC 读取）。
 *
 * <p>刻意只暴露「全量取键 + 行哈希」这一件事：
 * <ul>
 *   <li>不需要 ORDER BY（比对用哈希集合，不依赖顺序），大表更省；</li>
 *   <li>SQL 里带 {@code LIMIT maxKeys + 1}，用「多取一条」判断是否被截断，
 *       而不是先 COUNT 再比——避免两次查询之间数据变化导致误判。</li>
 * </ul>
 */
public interface ReconcileRowSource {

    /**
     * 扫描一侧数据。
     *
     * @param request 扫描参数（表、键列、比较列、可选范围、上限）
     * @return 扫描结果（含「是否被截断」）
     */
    ScanResult scan(ScanRequest request);

    /**
     * 取范围列的取值边界（B21 分片规划用）。
     *
     * <p>为什么需要它：分片要有「从哪切到哪」，否则用户得自己知道表里数据的时间/主键范围。
     * 由数据库给出 {@code MIN/MAX} 比让用户猜更可靠；两侧各取一次再取并集，
     * 才能保证分片**覆盖两侧全部数据**（否则目标端多出来的行永远不会被检查到）。
     *
     * <p>实现在表为空时返回 {@code null} 边界。
     */
    RangeBounds bounds(BoundsRequest request);

    /**
     * 边界请求。
     *
     * @param column 范围列（已由调用方校验，实现仍需过标识符白名单）
     */
    record BoundsRequest(
            DataSourceRecord datasource,
            String password,
            String qualifiedTable,
            String column) {
    }

    /**
     * 某列的最小/最大值（字符串形式，交给 {@code BackfillPlanner} 解析）。
     *
     * @param min 最小值；表为空时为 {@code null}
     * @param max 最大值；表为空时为 {@code null}
     */
    record RangeBounds(String min, String max) {

        public boolean isEmpty() {
            return min == null || max == null;
        }
    }

    /**
     * 扫描参数。
     *
     * @param datasource   连接信息（密码已解密）
     * @param qualifiedTable {@code db.table}
     * @param keyColumns   组合键列（目标列名，已校验标识符）
     * @param valueColumns 参与比对的列（含键列以外的列；可为空表示只比键）
     * @param predicate    可选的范围条件（由 {@code BackfillPlanner} 生成，已做注入防护）
     * @param maxKeys      最多扫描多少个键（超出即截断）
     */
    record ScanRequest(
            DataSourceRecord datasource,
            String password,
            String qualifiedTable,
            List<String> keyColumns,
            List<String> valueColumns,
            String predicate,
            int maxKeys) {
    }

    /**
     * 扫描结果。
     *
     * @param rows      扫描到的行（键文本 + 行哈希 + 规范化后的列值，顺序与列清单一致）
     * @param truncated 是否因为达到 maxKeys 而截断（true 表示**核对不完整**）
     */
    record ScanResult(List<ScannedRow> rows, boolean truncated) {
    }

    /**
     * 一行数据。
     *
     * @param keyText 组合键的规范化文本（用于展示与回查）
     * @param hash    整行哈希（判断同键两行是否完全一致）
     * @param values  规范化后的列值（键列在前，valueColumns 在后）
     */
    record ScannedRow(String keyText, String hash, List<String> values) {
    }
}
