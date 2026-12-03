-- B22：核对前置的 schema 对比
--
-- 为什么需要单独存表：schema 差异是**每张表一次**的结论（与分片无关，
-- 一个作业的所有分片共享同一份表结构），且需要逐条展示「哪一列、源类型、目标类型」。
-- 塞进 job 的 message 会丢失结构，用户只能看一句话、无法逐条处理。
--
-- severity 两档的语义（见 SchemaComparator）：
--   ERROR   —— 结构性不兼容（缺列 / 类型族不同），核对结论不可信，作业判 DIFF_FOUND
--   WARNING —— 同族但目标更窄，是否出问题取决于实际数据，只作为提示，不改判状态

CREATE TABLE sync_reconcile_schema_diff (
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    job_id        TEXT NOT NULL,
    severity      TEXT NOT NULL CHECK (severity IN ('ERROR', 'WARNING')),
    reason        TEXT NOT NULL CHECK (reason IN
                      ('MISSING_IN_SOURCE', 'MISSING_IN_SINK', 'TYPE_MISMATCH', 'PRECISION_LOSS')),
    column_name   TEXT NOT NULL,
    source_column TEXT,
    sink_column   TEXT,
    source_type   TEXT,
    sink_type     TEXT,
    message       TEXT NOT NULL,
    created_at    TEXT NOT NULL,
    FOREIGN KEY (job_id) REFERENCES sync_reconcile_job (id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS ix_sync_reconcile_schema_diff_job
    ON sync_reconcile_schema_diff (job_id, severity, id);

-- schema_checked 用来区分「检查过且干净」与「没检查」——
-- 两者都表现为差异计数为 0，但结论强度完全不同，不能混为一谈。
ALTER TABLE sync_reconcile_job ADD COLUMN schema_checked INTEGER NOT NULL DEFAULT 0;
ALTER TABLE sync_reconcile_job ADD COLUMN schema_errors INTEGER NOT NULL DEFAULT 0;
ALTER TABLE sync_reconcile_job ADD COLUMN schema_warnings INTEGER NOT NULL DEFAULT 0;
