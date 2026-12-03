-- B29：多余键修复（删除目标端多出、源端已不存在的行）
--
-- 为什么单独一张表、单独一套流程：
--   删除生产数据不可逆，不能"顺手做"。修复必须可预览、可确认、可审计，
--   并且删除依据必须是**执行时刻复核**的结果，而不是核对作业里存的抽样差异
--   （sync_reconcile_diff 只保存 sampleLimit 条，用它删除等于修一部分、假装修完）。
--
-- 设计约束：
--   1. 状态只有 PENDING → SUCCEEDED / FAILED，以及人工取消的 CANCELED；
--      执行是同步的（单次上限内），不需要巡检状态机；
--   2. snapshot_json 保存「删除前看到的行」（键 + 映射列值），供人工追溯/手工回补，
--      平台**不做自动回滚**（自动回滚是另一个方向的删除，风险更高）；
--   3. reason 必填：删除生产数据必须留下"为什么删"；
--   4. 同一任务同时只允许一条待确认（PENDING）的修复，避免重复计划互相踩。

CREATE TABLE sync_repair_job (
    id                TEXT PRIMARY KEY,
    task_id           TEXT NOT NULL,
    -- 依据哪次核对发起的（追溯用；删除依据仍是执行时刻的复核）
    reconcile_job_id  TEXT NOT NULL,
    repair_type       TEXT NOT NULL CHECK (repair_type IN ('EXTRA_KEYS')),
    sink_table        TEXT NOT NULL,
    key_columns       TEXT NOT NULL,
    status            TEXT NOT NULL CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED', 'CANCELED')),
    -- 计划删除的键数（复核时刻的结果）
    planned_keys      INTEGER NOT NULL DEFAULT 0,
    -- 实际删除的行数（Doris 返回的影响行数之和）
    deleted_rows      INTEGER NOT NULL DEFAULT 0,
    -- 执行前复核时发现「已经不满足删除条件」的键数（源端又有了）——这些不会被删
    skipped_keys      INTEGER NOT NULL DEFAULT 0,
    -- 删除前快照：键 + 该行映射列的值（JSON；有上限）
    snapshot_json     TEXT,
    reason            TEXT NOT NULL,
    message           TEXT,
    created_at        TEXT NOT NULL,
    updated_at        TEXT NOT NULL,
    finished_at       TEXT,
    FOREIGN KEY (task_id) REFERENCES sync_task (id) ON DELETE CASCADE,
    FOREIGN KEY (reconcile_job_id) REFERENCES sync_reconcile_job (id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS ix_sync_repair_job_task
    ON sync_repair_job (task_id, created_at DESC);

-- 同一任务同时只允许一条待确认的修复
CREATE UNIQUE INDEX IF NOT EXISTS ux_sync_repair_job_pending
    ON sync_repair_job (task_id)
    WHERE status = 'PENDING';
