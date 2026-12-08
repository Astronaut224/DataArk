-- 2026-12-08：JM 重建后的作业恢复（ADR-0057 / 台账 B69）——第一块：LOST 标记
--
-- 为什么单独建表，而不是给 sync_task_run 加列：
--   与 V023 / V026 的取舍一致（见 V026 头部注释）——sync_task_run 是状态机载体，
--   RunRecord 有 13 处构造点；为「标记/观测」加一列要动所有构造点，而它们和状态流转无关。
--   独立表 + run_id 作主键，写入侧只有一个入口，改动面最小。
--
-- 为什么必须落库：
--   现在 LOST 只有一条审计行 + message 文案。用文案匹配判断「能不能恢复」有两个硬伤：
--     1. 文案是给人看的，改一个字就崩；
--     2. 无法区分「作业自己丢了」和「用户点了停止之后作业才消失」——后者被自动恢复，
--        等于平台对抗操作者（ADR-0057 决策 3）。
--
-- from_status 的语义（写入时记录，只收这三态）：
--   RUNNING    作业自己丢了（JM 重建 / 被外部取消）→ **唯一**可进恢复候选的状态；
--   STOPPING   用户点了停止、停止过程中作业消失 → 不进候选；
--   SUBMITTING 提交窗口内进程重启等边界情形 → 不进候选（jobId 未必可信）。
CREATE TABLE IF NOT EXISTS sync_run_lost (
    run_id      TEXT PRIMARY KEY,
    task_id     TEXT NOT NULL,
    from_status TEXT NOT NULL CHECK (from_status IN ('RUNNING', 'STOPPING', 'SUBMITTING')),
    lost_at     TEXT NOT NULL,
    FOREIGN KEY (run_id) REFERENCES sync_task_run (id) ON DELETE CASCADE,
    FOREIGN KEY (task_id) REFERENCES sync_task (id) ON DELETE CASCADE
);

-- 候选查询按 task 取最新一条；降序便于后续「按时间看最近丢的是谁」
CREATE INDEX IF NOT EXISTS ix_sync_run_lost_task ON sync_run_lost (task_id, lost_at DESC);
