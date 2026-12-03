-- V0.3.0：采样表扩展引擎健康指标（checkpoint 时长、背压）
--
-- 为什么放采样表而不是 run 快照：这两项要看趋势（"checkpoint 越拖越久"是危险信号），
-- 单个最新值看不出恶化过程。
--
-- 两列都可为空。特别注意 Flink 用 **-1** 表示"没有值"（例如作业还没完成过 checkpoint），
-- 采集端必须把它转成 NULL，否则界面会显示 -1 毫秒这种无意义数字。
ALTER TABLE sync_run_metric_sample ADD COLUMN checkpoint_duration_ms INTEGER;
ALTER TABLE sync_run_metric_sample ADD COLUMN backpressure_ms INTEGER;
