-- T006：任务运行记录（提交/恢复 → 状态 → 停止）
-- 约定：
--   * 一次提交或恢复产生一条 run，run 引用不可变的任务版本（task_version）；
--   * 「同一任务最多一个活跃 run」由**部分唯一索引**在数据库层保证，
--     避免并发点击提交产生两个 Flink 作业；
--   * job_id 由 Flink CDC CLI 输出解析得到，是幂等排查与停止的唯一句柄；
--   * message 只保留脱敏摘要（不含 YAML、密码、连接串）。

CREATE TABLE IF NOT EXISTS sync_task_run (
    id              TEXT PRIMARY KEY,
    task_id         TEXT NOT NULL,
    task_version    INTEGER NOT NULL,
    job_id          TEXT,
    status          TEXT NOT NULL CHECK (status IN
                        ('SUBMITTING', 'RUNNING', 'STOPPING', 'STOPPED', 'CANCELED', 'FAILED', 'FINISHED')),
    trigger         TEXT NOT NULL CHECK (trigger IN ('SUBMIT', 'RESUME')),
    savepoint_path  TEXT,
    message         TEXT,
    created_at      TEXT NOT NULL,
    started_at      TEXT,
    ended_at        TEXT,
    updated_at      TEXT NOT NULL,
    FOREIGN KEY (task_id) REFERENCES sync_task (id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS ix_sync_task_run_task ON sync_task_run (task_id, created_at DESC);

-- 部分唯一索引：每个任务最多一个活跃 run（SUBMITTING/RUNNING/STOPPING）
CREATE UNIQUE INDEX IF NOT EXISTS ux_sync_task_run_active
    ON sync_task_run (task_id)
    WHERE status IN ('SUBMITTING', 'RUNNING', 'STOPPING');
