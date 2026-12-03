-- V0.3.0：运行指标采样表（延迟 + 吞吐趋势的数据底座）
--
-- 为什么不能只靠 sync_task_run 上的"最新快照"：
--   * 延迟要画趋势、吐量要按小时聚合，都需要时间序列；
--   * 快照只能回答"现在多少",回答不了"过去 24 小时处理了多少"。
--
-- 为什么把 rows_delta 存在采样行里，而不是查询时对累积值做差分：
--   1. 差分查询要按 run 做窗口函数（SQLite 窗口函数可用但语句复杂且慢）；
--   2. 采集中断（服务重启）后，差分会在缺口处算出虚高的尖峰；落库时算好更可控。
--
-- cdc_lag_ms 来自 Flink CDC 源算子的 currentFetchEventTimeLag（毫秒）。
-- 为什么用 ms 而不是秒：亚秒级延迟是常态，用秒会全变成 0。
CREATE TABLE IF NOT EXISTS sync_run_metric_sample (
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    run_id        TEXT    NOT NULL,
    task_id       TEXT    NOT NULL,
    sampled_at    TEXT    NOT NULL,
    /** Source 累计读取（作业启动以来） */
    source_reads  INTEGER,
    /** Sink 累计进入（作业启动以来，不等于落库成功数） */
    sink_writes   INTEGER,
    /** 本次采样相对上一次的增量（吞吐基础数据）；首次采样为 NULL */
    rows_delta    INTEGER,
    /** CDC 源算子 currentFetchEventTimeLag，毫秒 */
    cdc_lag_ms    INTEGER,
    FOREIGN KEY (run_id) REFERENCES sync_task_run (id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS ix_run_metric_sampled_at ON sync_run_metric_sample (sampled_at);
CREATE INDEX IF NOT EXISTS ix_run_metric_run ON sync_run_metric_sample (run_id, sampled_at DESC);
