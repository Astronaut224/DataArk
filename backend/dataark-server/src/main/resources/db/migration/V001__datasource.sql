-- T002：数据源管理基础表
-- 约定：
--   * 仅保存非敏感连接信息；密码以密文单独存放（sync_datasource_secret）
--   * 时间统一为 ISO-8601 UTC 字符串
--   * 逻辑删除不启用：删除数据源即级联删除密文（T002 阶段无任务引用）

CREATE TABLE IF NOT EXISTS sync_datasource (
    id              TEXT PRIMARY KEY,
    name            TEXT NOT NULL,
    type            TEXT NOT NULL CHECK (type IN ('MYSQL', 'DORIS')),
    host            TEXT NOT NULL,
    port            INTEGER NOT NULL,
    http_port       INTEGER,
    database_name   TEXT,
    username        TEXT NOT NULL,
    status          TEXT NOT NULL DEFAULT 'UNKNOWN' CHECK (status IN ('UNKNOWN', 'UP', 'DOWN')),
    last_checked_at TEXT,
    config_version  INTEGER NOT NULL DEFAULT 1,
    description     TEXT,
    created_at      TEXT NOT NULL,
    updated_at      TEXT NOT NULL
);

CREATE UNIQUE INDEX IF NOT EXISTS ux_sync_datasource_name ON sync_datasource (name);

CREATE TABLE IF NOT EXISTS sync_datasource_secret (
    datasource_id TEXT PRIMARY KEY,
    ciphertext    TEXT NOT NULL,
    nonce         TEXT NOT NULL,
    key_id        TEXT NOT NULL,
    created_at    TEXT NOT NULL,
    updated_at    TEXT NOT NULL,
    FOREIGN KEY (datasource_id) REFERENCES sync_datasource (id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS sync_audit_log (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    actor       TEXT NOT NULL,
    action      TEXT NOT NULL,
    object_type TEXT NOT NULL,
    object_id   TEXT,
    result      TEXT NOT NULL,
    detail      TEXT,
    created_at  TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS ix_sync_audit_log_object ON sync_audit_log (object_type, object_id);
