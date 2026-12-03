-- T009：Kettle 迁移记录（只读解析结果留痕，便于审计与复查）
--
-- 说明：
--   1. 报告与草稿以 JSON 存原文，便于界面直接展示与后续对比；
--   2. **不保存任何可执行内容**（脚本/命令）——解析器本身就不把它们放进报告；
--   3. stored_name 只存原始文件名用于展示，文件内容不落盘（解析完即丢弃）。

CREATE TABLE sync_migration (
    id            TEXT PRIMARY KEY,
    file_name     TEXT NOT NULL,
    file_size     INTEGER NOT NULL,
    kind          TEXT NOT NULL CHECK (kind IN ('TRANSFORMATION', 'JOB', 'ZIP')),
    kettle_name   TEXT,
    step_count    INTEGER NOT NULL DEFAULT 0,
    migratable    INTEGER NOT NULL DEFAULT 0,
    unsupported   INTEGER NOT NULL DEFAULT 0,
    report_json   TEXT NOT NULL,
    draft_json    TEXT,
    created_at    TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS ix_sync_migration_created
    ON sync_migration (created_at DESC);
