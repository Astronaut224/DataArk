-- B20：按差异键补数（补数联动）
--
-- 需要两处变更：
--   1. 新增 keys 列：差异键列表必须持久化，补数作业才能「可复现、可续跑」，
--      不依赖核对记录是否还在；
--   2. mode 的 CHECK 加上 'KEYS'，且 range_start/range_end 必须允许为空
--      （KEYS 模式没有起止值）。
--
-- SQLite 不支持直接修改 NOT NULL 约束，因此按 V005 的既有做法**重建表并迁移数据**。

CREATE TABLE sync_backfill_job_new (
    id            TEXT PRIMARY KEY,
    task_id       TEXT NOT NULL,
    task_version  INTEGER NOT NULL,
    table_name    TEXT NOT NULL,
    sink_table    TEXT NOT NULL,
    mode          TEXT NOT NULL CHECK (mode IN ('TIME', 'KEY', 'KEYS')),
    range_column  TEXT NOT NULL,
    -- KEYS 模式下没有起止值，允许为空（其它模式下由服务层保证非空）
    range_start   TEXT,
    range_end     TEXT,
    -- KEYS 模式的差异键（逗号分隔整数）；其它模式为 NULL
    keys          TEXT,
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

INSERT INTO sync_backfill_job_new (
    id, task_id, task_version, table_name, sink_table, mode, range_column, range_start, range_end,
    keys, shard_count, batch_size, max_attempts, status, cancel_requested, total_shards,
    succeeded_shards, failed_shards, rows_loaded, message, created_at, started_at, ended_at, updated_at)
SELECT id, task_id, task_version, table_name, sink_table, mode, range_column, range_start, range_end,
       NULL, shard_count, batch_size, max_attempts, status, cancel_requested, total_shards,
       succeeded_shards, failed_shards, rows_loaded, message, created_at, started_at, ended_at, updated_at
FROM sync_backfill_job;

DROP TABLE sync_backfill_job;
ALTER TABLE sync_backfill_job_new RENAME TO sync_backfill_job;

CREATE INDEX IF NOT EXISTS ix_backfill_job_task ON sync_backfill_job (task_id, created_at DESC);

-- 同一任务最多一个未结束的补数作业（部分唯一索引，需在重建后重新创建）
CREATE UNIQUE INDEX IF NOT EXISTS ux_backfill_job_active
    ON sync_backfill_job (task_id)
    WHERE status IN ('PLANNED', 'RUNNING');

CREATE INDEX IF NOT EXISTS ix_sync_backfill_job_status ON sync_backfill_job (status);
