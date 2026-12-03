package com.dataark.server.task.dto;

import java.time.Instant;
import java.util.List;

/**
 * 单个任务的实时指标视图（V0.3.2）。
 *
 * <p>任务详情页原来挂着「处理量、CDC 延迟等指标平台尚未采集」——其实数据早就在
 * {@code sync_run_metric_sample} 里了，只是没有按任务维度取出来的接口。这里补上。
 *
 * <p>口径与首页总览**完全一致**（ADR-0049），避免同一个词在两处含义不同：
 * <ul>
 *   <li>{@code processedRows}：窗口内 {@code rows_delta} 之和 = Source 读取行数的增量，
 *       不是"新增目标行数"，也不是 Doris 落库成功数；</li>
 *   <li>{@code cdcLagMs}：Flink CDC 源算子 {@code currentFetchEventTimeLag}，取各 subtask 最大值。</li>
 * </ul>
 *
 * <p>{@code available=false} 表示窗口内没有任何采样（任务没跑过 / 引擎未配置），
 * 界面要显示「未接入」而不是 0——0 的含义是"确实处理了 0 行"。
 *
 * @param window         查询窗口（24h 等），界面要写清楚，否则"处理量 0"会被误解成总量
 * @param processedRows  窗口内处理行数
 * @param cdcLagMs       最近一次延迟（毫秒）；没读到为 null
 * @param cdcLagAt       该延迟的采样时间（过时读数要提示）
 * @param checkpointMs   最近一次 checkpoint 耗时（毫秒）
 * @param throughput     按小时的吞吐点（不补 0）
 */
public record TaskMetricsView(
        String taskId,
        String window,
        boolean available,
        Long processedRows,
        Long cdcLagMs,
        Instant cdcLagAt,
        Long checkpointMs,
        List<Point> throughput) {

    /** 吞吐趋势的一个小时桶。 */
    public record Point(Instant bucket, long rows) {
    }

    /** 还没采到任何数据时的占位。 */
    public static TaskMetricsView unavailable(String taskId, String window) {
        return new TaskMetricsView(taskId, window, false, null, null, null, null, List.of());
    }
}
