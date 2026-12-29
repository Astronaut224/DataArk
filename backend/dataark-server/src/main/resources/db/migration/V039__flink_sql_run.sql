-- R3-T03：Flink SQL 独立运行记录/生命周期。
-- 约定：
--   * 同一任务同一时刻最多一个活跃运行：部分唯一索引兜底（无 QUEUED 状态）；已有运行不排队；
--   * 运行记录绑定创建时的不可变任务版本；运行表不存 SQL/凭据，只存脱敏摘要与 jobId/专属端点；
--   * 专属集群按 run 申请、按 run 释放；端点落库便于状态查询/取消始终打到同一套集群。

CREATE TABLE IF NOT EXISTS flink_sql_run (
    id                 TEXT PRIMARY KEY,
    task_id            TEXT NOT NULL,
    task_version       INTEGER NOT NULL,
    job_id             TEXT,
    job_name           TEXT NOT NULL,
    status             TEXT NOT NULL
                       CHECK (status IN ('SUBMITTING', 'RUNNING', 'STOPPING', 'STOPPED',
                                         'CANCELED', 'FAILED', 'FINISHED')),
    trigger_type       TEXT NOT NULL DEFAULT 'SUBMIT',
    parallelism        INTEGER NOT NULL DEFAULT 1,
    message            TEXT,
    flink_state        TEXT,
    cluster_id         TEXT,
    cluster_rest_url   TEXT,
    cluster_rpc_address TEXT,
    cluster_rest_port  INTEGER,
    created_by         TEXT NOT NULL DEFAULT 'system',
    created_at         TEXT NOT NULL,
    started_at         TEXT,
    ended_at           TEXT,
    updated_at         TEXT NOT NULL,
    FOREIGN KEY (task_id) REFERENCES flink_sql_task (id) ON DELETE CASCADE
);

CREATE UNIQUE INDEX IF NOT EXISTS ux_flink_sql_run_active
    ON flink_sql_run (task_id)
    WHERE status IN ('SUBMITTING', 'RUNNING', 'STOPPING');
CREATE INDEX IF NOT EXISTS ix_flink_sql_run_task
    ON flink_sql_run (task_id, created_at);
