-- T007：历史补数（分片规划 + 执行进度 + 断点续跑）
-- 约定：
--   * 一个 backfill job 对应一次「把某张表的历史区间补到 Doris」的作业；
--   * 分片在创建时一次性规划并落库，**执行只更新分片状态**，不重新规划（保证可复现）；
--   * predicate 由平台用白名单列名 + 数值/时间字面量生成，绝不拼接用户输入；
--   * 同一任务同时只允许一个未结束的补数作业（部分唯一索引兜底）；
--   * cancel_requested 由取消接口置位，执行器在分片之间检查。

CREATE TABLE IF NOT EXISTS sync_backfill_job (
    id            TEXT PRIMARY KEY,
    task_id       TEXT NOT NULL,
    task_version  INTEGER NOT NULL,
    table_name    TEXT NOT NULL,
    sink_table    TEXT NOT NULL,
    mode          TEXT NOT NULL CHECK (mode IN ('TIME', 'KEY')),
    range_column  TEXT NOT NULL,
    range_start   TEXT NOT NULL,
    range_end     TEXT NOT NULL,
    shard_count   INTEGER NOT NULL,
    batch_size    INTEGER NOT NULL,
    max_attempts  INTEGER NOT NULL,
    status        TEXT NOT NULL CHECK (status IN
                      ('PLANNED', 'RUNNING', 'SUCCEEDED', 'PARTIAL', 'FAILED', 'CANCELED')),
    cancel_requested INTEGER NOT NULL DEFAULT 0,
    total_shards  INTEGER NOT NULL,
    succeeded_shards INTEGER NOT NULL DEFAULT 0,
    failed_shards INTEGER NOT NULL DEFAULT 0,
    rows_loaded   INTEGER NOT NULL DEFAULT 0,
    message       TEXT,
    created_at    TEXT NOT NULL,
    started_at    TEXT,
    ended_at      TEXT,
    updated_at    TEXT NOT NULL,
    FOREIGN KEY (task_id) REFERENCES sync_task (id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS ix_backfill_job_task ON sync_backfill_job (task_id, created_at DESC);

-- 同一任务最多一个未结束的补数作业，避免两个补数同时写同一目标表
CREATE UNIQUE INDEX IF NOT EXISTS ux_backfill_job_active
    ON sync_backfill_job (task_id)
    WHERE status IN ('PLANNED', 'RUNNING');

CREATE TABLE IF NOT EXISTS sync_backfill_shard (
    id          TEXT PRIMARY KEY,
    job_id      TEXT NOT NULL,
    shard_index INTEGER NOT NULL,
    predicate   TEXT NOT NULL,
    status      TEXT NOT NULL CHECK (status IN ('PENDING', 'RUNNING', 'SUCCEEDED', 'FAILED', 'SKIPPED')),
    attempts    INTEGER NOT NULL DEFAULT 0,
    rows_read   INTEGER NOT NULL DEFAULT 0,
    rows_loaded INTEGER NOT NULL DEFAULT 0,
    last_error  TEXT,
    started_at  TEXT,
    ended_at    TEXT,
    updated_at  TEXT NOT NULL,
    FOREIGN KEY (job_id) REFERENCES sync_backfill_job (id) ON DELETE CASCADE
);

CREATE UNIQUE INDEX IF NOT EXISTS ux_backfill_shard ON sync_backfill_shard (job_id, shard_index);
