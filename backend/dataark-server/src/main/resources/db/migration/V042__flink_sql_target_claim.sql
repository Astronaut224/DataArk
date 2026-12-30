-- R3-R04：Flink SQL 目标写入声明。
-- 目标身份 = 目标 Doris 数据源 + 库.表；主键唯一约束保证同一目标只有一个 owner。
-- task_id 为空表示历史多写入者冲突占位，不指定赢家，继续阻止新写入。
CREATE TABLE IF NOT EXISTS flink_sql_target_claim (
    sink_datasource_id TEXT NOT NULL,
    target_table       TEXT NOT NULL,
    task_id            TEXT,
    task_version       INTEGER,
    created_at         TEXT NOT NULL,
    updated_at         TEXT NOT NULL,
    PRIMARY KEY (sink_datasource_id, target_table),
    CHECK ((task_id IS NULL AND task_version IS NULL)
        OR (task_id IS NOT NULL AND task_version IS NOT NULL)),
    FOREIGN KEY (task_id) REFERENCES flink_sql_task (id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS ix_flink_sql_target_claim_task
    ON flink_sql_target_claim (task_id);
