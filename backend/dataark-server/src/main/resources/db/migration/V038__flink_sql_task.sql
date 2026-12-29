-- R3-T02：Flink SQL 流式任务的独立持久化模型与不可变版本。
-- 约定：
--   * 不改 sync_task*；Flink SQL 任务/版本独立建表；
--   * 版本行只增不改：应用层只 INSERT，数据库层 BEFORE UPDATE 触发器兜底；
--   * 版本快照 spec_json 不含任何凭据（只保存 SQL 原文、规范化查询模型、脱敏预览、结构指纹）；
--   * 每个任务占两个互不重叠的 server-id 区间（左表/右表）；区间格式校验与跨任务重叠由服务层检查，
--     单列唯一索引保证同一列的精确重复在并发下失败。

CREATE TABLE IF NOT EXISTS flink_sql_task (
    id                     TEXT PRIMARY KEY,
    name                   TEXT NOT NULL,
    description            TEXT,
    source_datasource_id   TEXT NOT NULL,
    sink_datasource_id     TEXT NOT NULL,
    current_version        INTEGER NOT NULL DEFAULT 1,
    left_server_id         TEXT NOT NULL,
    right_server_id        TEXT NOT NULL,
    created_by             TEXT NOT NULL DEFAULT 'system',
    created_at             TEXT NOT NULL,
    updated_at             TEXT NOT NULL,
    CHECK (left_server_id <> right_server_id),
    FOREIGN KEY (source_datasource_id) REFERENCES sync_datasource (id),
    FOREIGN KEY (sink_datasource_id) REFERENCES sync_datasource (id)
);

CREATE UNIQUE INDEX IF NOT EXISTS ux_flink_sql_task_name
    ON flink_sql_task (name);
CREATE UNIQUE INDEX IF NOT EXISTS ux_flink_sql_task_left_server_id
    ON flink_sql_task (left_server_id);
CREATE UNIQUE INDEX IF NOT EXISTS ux_flink_sql_task_right_server_id
    ON flink_sql_task (right_server_id);
CREATE INDEX IF NOT EXISTS ix_flink_sql_task_sink
    ON flink_sql_task (sink_datasource_id);

CREATE TABLE IF NOT EXISTS flink_sql_task_version (
    id                 TEXT PRIMARY KEY,
    task_id            TEXT NOT NULL,
    version            INTEGER NOT NULL,
    spec_json          TEXT NOT NULL,
    checksum           TEXT NOT NULL,
    sql_preview_masked TEXT,
    created_at         TEXT NOT NULL,
    created_by         TEXT NOT NULL DEFAULT 'system',
    FOREIGN KEY (task_id) REFERENCES flink_sql_task (id) ON DELETE CASCADE
);

CREATE UNIQUE INDEX IF NOT EXISTS ux_flink_sql_task_version
    ON flink_sql_task_version (task_id, version);

CREATE TRIGGER IF NOT EXISTS trg_flink_sql_task_version_immutable
BEFORE UPDATE ON flink_sql_task_version
BEGIN
    SELECT RAISE(ABORT, 'flink_sql_task_version 不可修改（版本必须不可变）');
END;
