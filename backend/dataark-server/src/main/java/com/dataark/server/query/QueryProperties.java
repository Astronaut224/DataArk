package com.dataark.server.query;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 只读查询限额（ADR-0042）。
 *
 * <p>这些值决定「一次查询最多能给平台带来多大代价」。默认值刻意保守：
 * 平台是管理面，不该因为有人在页面上点了一次 {@code SELECT * FROM 大表} 而卡住所有人的请求。
 *
 * @param maxRows            单次返回的最大行数（默认 500）
 * @param hardMaxRows        调用方可申请的上限（默认 5000）；超过按此截断
 * @param timeoutSeconds     单次查询超时（默认 10s）
 * @param hardTimeoutSeconds 调用方可申请的超时上限（默认 60s）
 * @param maxCellChars       单个单元格的字符上限（默认 1000，超出截断并告警）
 * @param maxResultBytes     单次结果的字节上限（默认 8MB，达到即停止读取并标截断）
 * @param maxConcurrent      全局并发查询数（默认 4）；满了返回 429 而不是排队
 */
@ConfigurationProperties(prefix = "dataark.query")
public record QueryProperties(
        Integer maxRows,
        Integer hardMaxRows,
        Integer timeoutSeconds,
        Integer hardTimeoutSeconds,
        Integer maxCellChars,
        Integer maxResultBytes,
        Integer maxConcurrent) {

    public int rows() {
        return positiveOr(maxRows, 500);
    }

    public int hardRows() {
        return Math.max(rows(), positiveOr(hardMaxRows, 5000));
    }

    public int timeout() {
        return positiveOr(timeoutSeconds, 10);
    }

    public int hardTimeout() {
        return Math.max(timeout(), positiveOr(hardTimeoutSeconds, 60));
    }

    public int cellChars() {
        return positiveOr(maxCellChars, 1000);
    }

    public int resultBytes() {
        return positiveOr(maxResultBytes, 8 * 1024 * 1024);
    }

    public int concurrency() {
        return positiveOr(maxConcurrent, 4);
    }

    private static int positiveOr(Integer value, int fallback) {
        return value == null || value <= 0 ? fallback : value;
    }
}
