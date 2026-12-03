-- T005：同步任务与不可变版本
-- 约定：
--   * sync_task 只保存任务级元信息与“当前版本号”指针；
--   * sync_task_version 保存每一次变更的完整 TaskSpec 快照，**只增不改**：
--     通过 BEFORE UPDATE 触发器在数据库层拒绝修改，避免任何代码路径悄悄改写历史；
--   * 版本不进 spec 的密码：密码只在提交时从 datasource 密文解密，快照不含任何凭据；
--   * checksum 为 spec_json 的 SHA-256，用于审计与重复提交判定。

CREATE TABLE IF NOT EXISTS sync_task (
    id                     TEXT PRIMARY KEY,
    name                   TEXT NOT NULL,
    description            TEXT,
    source_datasource_id   TEXT NOT NULL,
    sink_datasource_id     TEXT NOT NULL,
    status                 TEXT NOT NULL DEFAULT 'DISABLED' CHECK (status IN ('ENABLED', 'DISABLED')),
    current_version        INTEGER NOT NULL DEFAULT 1,
    parallelism            INTEGER NOT NULL DEFAULT 1,
    schema_change_behavior TEXT NOT NULL DEFAULT 'lenient',
    created_at             TEXT NOT NULL,
    updated_at             TEXT NOT NULL,
    FOREIGN KEY (source_datasource_id) REFERENCES sync_datasource (id),
    FOREIGN KEY (sink_datasource_id) REFERENCES sync_datasource (id)
);

CREATE UNIQUE INDEX IF NOT EXISTS ux_sync_task_name ON sync_task (name);
CREATE INDEX IF NOT EXISTS ix_sync_task_sink ON sync_task (sink_datasource_id);

CREATE TABLE IF NOT EXISTS sync_task_version (
    id           TEXT PRIMARY KEY,
    task_id      TEXT NOT NULL,
    version      INTEGER NOT NULL,
    spec_json    TEXT NOT NULL,
    checksum     TEXT NOT NULL,
    yaml_preview TEXT,
    created_at   TEXT NOT NULL,
    created_by   TEXT NOT NULL DEFAULT 'system',
    FOREIGN KEY (task_id) REFERENCES sync_task (id) ON DELETE CASCADE
);

CREATE UNIQUE INDEX IF NOT EXISTS ux_sync_task_version ON sync_task_version (task_id, version);

CREATE TRIGGER IF NOT EXISTS trg_sync_task_version_immutable
BEFORE UPDATE ON sync_task_version
BEGIN
    SELECT RAISE(ABORT, 'sync_task_version 不可修改（版本必须不可变）');
END;
