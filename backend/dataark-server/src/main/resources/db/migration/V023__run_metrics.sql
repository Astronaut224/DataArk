-- V0.3.0：运行记录保存 Flink 作业指标快照
--
-- 为什么落在 sync_task_run 而不是新建指标表：
--   1. 指标天然属于"某次运行"，run 结束就冻结，和 run 同生命周期；
--   2. 总览只需要"每个任务最新一次运行"的读数，同表一条 SQL 就能取，不用 join；
--   3. 历史指标需求真正出现时再拆时序表（那时是按时间序列采样，语义不同）。
--
-- 三列都可为空：引擎未配置、作业已结束、或该版本 Flink 不暴露对应指标时，
-- 保持 NULL 表示"未采集"。**不要写 0** —— 0 会被读成"确实处理了 0 条"。
ALTER TABLE sync_task_run ADD COLUMN source_reads INTEGER;
ALTER TABLE sync_task_run ADD COLUMN sink_writes INTEGER;
ALTER TABLE sync_task_run ADD COLUMN metrics_at TEXT;
