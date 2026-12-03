-- T008：数据核对（数量 / 缺失键 / 多余键 / 字段差异 分开报告）
--
-- 设计要点：
--   1. 每次核对是一条 job，统计与抽样差异分开存；
--   2. truncated=1 表示「达到 max_keys 上限，未完整核对」——结论必须如实标注，不能假装通过；
--   3. sequence_protected 记录任务当时是否配置 sequence 列：未配置时报告要提示
--      「可能受历史并发/乱序写入影响」（B05/B07 的已知限制）。

CREATE TABLE sync_reconcile_job (
    id                 TEXT PRIMARY KEY,
    task_id            TEXT NOT NULL,
    task_name          TEXT NOT NULL,
    task_version       INTEGER NOT NULL,
    table_name         TEXT NOT NULL,
    sink_table         TEXT NOT NULL,
    key_columns        TEXT NOT NULL,
    compared_columns   TEXT NOT NULL,
    range_mode         TEXT,
    range_column       TEXT,
    range_start        TEXT,
    range_end          TEXT,
    max_keys           INTEGER NOT NULL,
    sample_limit       INTEGER NOT NULL,
    status             TEXT NOT NULL CHECK (status IN
                          ('PENDING', 'RUNNING', 'SUCCEEDED', 'DIFF_FOUND', 'FAILED', 'CANCELED')),
    source_rows        INTEGER NOT NULL DEFAULT 0,
    sink_rows          INTEGER NOT NULL DEFAULT 0,
    source_keys        INTEGER NOT NULL DEFAULT 0,
    sink_keys          INTEGER NOT NULL DEFAULT 0,
    missing_keys       INTEGER NOT NULL DEFAULT 0,
    extra_keys         INTEGER NOT NULL DEFAULT 0,
    field_diffs        INTEGER NOT NULL DEFAULT 0,
    truncated          INTEGER NOT NULL DEFAULT 0,
    sequence_protected INTEGER NOT NULL DEFAULT 0,
    message            TEXT,
    created_at         TEXT NOT NULL,
    started_at         TEXT,
    ended_at           TEXT,
    updated_at         TEXT NOT NULL,
    FOREIGN KEY (task_id) REFERENCES sync_task (id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS ix_sync_reconcile_job_task
    ON sync_reconcile_job (task_id, created_at DESC);

-- 抽样差异：kind=MISSING|EXTRA|FIELD
CREATE TABLE sync_reconcile_diff (
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    job_id        TEXT NOT NULL,
    kind          TEXT NOT NULL CHECK (kind IN ('MISSING', 'EXTRA', 'FIELD')),
    key_value     TEXT NOT NULL,
    column_name   TEXT,
    source_value  TEXT,
    sink_value    TEXT,
    created_at    TEXT NOT NULL,
    FOREIGN KEY (job_id) REFERENCES sync_reconcile_job (id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS ix_sync_reconcile_diff_job
    ON sync_reconcile_diff (job_id, kind, id);
