-- B21 核对分片
--
-- 背景：核对是「两侧各扫一次、全部行装内存比对」，单次硬上限 50 万键（MAX_MAX_KEYS）。
-- 500 万行的表只能人工切 10 次核对 —— 既容易漏切，也没法续跑。
--
-- 本迁移引入「片」作为核对的执行与结果单元：
--   1. 一片 = 一个范围谓词 + 一次两侧扫描 + 一次比对；
--   2. **片是结果的唯一来源**：作业级 missing/extra/field 等数字在结束时由片汇总得出，
--      因此重试只重跑失败片也不会重复计数（这是「断点续跑」正确性的关键）；
--   3. 差异样本按片归属（shard_id），重试时只清理失败片的样本，成功片的样本保留。

ALTER TABLE sync_reconcile_job ADD COLUMN shard_count INTEGER NOT NULL DEFAULT 1;

-- 差异样本归属到片；历史行为 NULL（单次核对没有片的概念）
ALTER TABLE sync_reconcile_diff ADD COLUMN shard_id INTEGER;

CREATE INDEX IF NOT EXISTS ix_sync_reconcile_diff_shard
    ON sync_reconcile_diff (job_id, shard_id);

CREATE TABLE sync_reconcile_shard (
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    job_id        TEXT NOT NULL,
    shard_index   INTEGER NOT NULL,
    -- 实际使用的谓词：落库是为了「结论可复现」——事后能说清这一片到底比了哪一段
    predicate     TEXT,
    status        TEXT NOT NULL CHECK (status IN ('PLANNED', 'RUNNING', 'SUCCEEDED', 'FAILED', 'SKIPPED')),
    source_keys   INTEGER NOT NULL DEFAULT 0,
    sink_keys     INTEGER NOT NULL DEFAULT 0,
    missing_keys  INTEGER NOT NULL DEFAULT 0,
    extra_keys    INTEGER NOT NULL DEFAULT 0,
    field_diffs   INTEGER NOT NULL DEFAULT 0,
    truncated     INTEGER NOT NULL DEFAULT 0,
    attempts      INTEGER NOT NULL DEFAULT 0,
    last_error    TEXT,
    started_at    TEXT,
    ended_at      TEXT,
    created_at    TEXT NOT NULL,
    UNIQUE (job_id, shard_index),
    FOREIGN KEY (job_id) REFERENCES sync_reconcile_job (id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS ix_sync_reconcile_shard_job
    ON sync_reconcile_shard (job_id, shard_index);
