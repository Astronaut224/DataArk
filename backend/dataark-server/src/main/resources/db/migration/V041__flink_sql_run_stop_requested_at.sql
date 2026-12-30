-- R3-R01：停止超时从 Flink SQL 运行自身持久化的停止请求时间起算。
-- 历史 STOPPING 记录允许为空；第一次巡检观察时补记时间，再按 10 分钟窗口收敛。
ALTER TABLE flink_sql_run ADD COLUMN stop_requested_at TEXT;
