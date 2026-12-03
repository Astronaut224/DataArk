package com.dataark.server.backfill;

/** 分片模式：按时间区间切、按主键数值区间切，或按差异键列表切（B20 补数联动）。 */
public enum BackfillMode {
    /** 时间列（DATETIME/TIMESTAMP）区间切分，适合按天/小时补数。 */
    TIME,
    /** 数值主键区间切分，适合无时间列或按主键均匀分布的表。 */
    KEY,
    /**
     * 按**差异键列表**切分（来自核对的缺失键/字段差异键）。
     *
     * <p>只支持整数主键：键值一律解析为 {@code long} 后再生成字面量，
     * 从而保持「用户字符串永不进入 predicate」这条注入防护（见 ADR-0018）。
     */
    KEYS
}
