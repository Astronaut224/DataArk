-- V0.3.1：checkpoint 状态快照（独立表，与 run 一对一）
--
-- 为什么**不**加列到 sync_task_run：
--   与 V023 的取舍一致（见 RunRepository.findLatestMetricsPerTask 的注释）——
--   sync_task_run 是状态机的载体，RunRecord 有 13 处构造点；
--   把采集侧的指标塞进去，每加一列都要改所有构造点，而它们和状态流转毫无关系。
--   checkpoint 是"采集到的观测值"，写坏了不该影响状态判断，独立表最安全。
--
-- 为什么不用 V025 的采样表：
--   那里是**时序**（每次采样一行，做趋势）；这里要的是"当前这次运行最新的 checkpoint 状态"，
--   一个 run 只有一行，界面读它不用排序取最新。
--
-- 为什么计数要分开存 completed/failed/restored：
--   只存时长回答不了"有没有在持续失败"。三者配合才能区分：
--     全为 NULL      → 还没跑够一个 checkpoint 周期（正常启动态）
--     failed 持续增长 → 状态后端/存储有问题（危险信号）
--     restored > 0   → 这次是从 checkpoint/保存点恢复出来的（运维关心）
--
-- 全部可空。Flink 用 -1 表示"没有值"，采集端必须转 NULL；
-- **不要写 0** —— 0 会被读成"确实成功过 0 次"，与"没采到"语义完全不同。
CREATE TABLE IF NOT EXISTS sync_run_checkpoint (
    run_id            TEXT PRIMARY KEY,
    task_id           TEXT    NOT NULL,
    completed         INTEGER,
    failed            INTEGER,
    restored          INTEGER,
    in_progress       INTEGER,
    total             INTEGER,
    last_id           INTEGER,
    last_size_bytes   INTEGER,
    last_duration_ms  INTEGER,
    last_at           TEXT,
    external_path     TEXT,
    collected_at      TEXT    NOT NULL,
    FOREIGN KEY (run_id) REFERENCES sync_task_run (id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS ix_run_checkpoint_task ON sync_run_checkpoint (task_id);
