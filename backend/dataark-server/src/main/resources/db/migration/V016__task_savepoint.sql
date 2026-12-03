-- B03：保存点纳入平台管理（登记 + 列出 + 删除）
--
-- 为什么要单独一张表：保存点此前只以「某个 run 的一个字段」存在，
-- 结果就是——任务的第 3 次运行生成过一个保存点，第 5 次运行又覆盖了字段，
-- 前一个保存点就从平台视野里消失了（文件还在磁盘/HDFS 上，没人知道、也没人清理）。
-- 登记表以 **path 唯一**为主键语义：同一个保存点被多次引用也只算一条。
--
-- status 语义：
--   ACTIVE   可用（存在，可用于恢复）
--   DELETING 已发起删除（异步操作在进行，避免重复点击）
--   DELETED  已删除（目录应已释放）
--   FAILED   删除失败（message 里有原因）

CREATE TABLE sync_task_savepoint (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    task_id     TEXT NOT NULL,
    run_id      TEXT,
    path        TEXT NOT NULL UNIQUE,
    trigger_id  TEXT,
    status      TEXT NOT NULL CHECK (status IN ('ACTIVE', 'DELETING', 'DELETED', 'FAILED')),
    message     TEXT,
    created_at  TEXT NOT NULL,
    deleted_at  TEXT,
    FOREIGN KEY (task_id) REFERENCES sync_task (id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS ix_sync_task_savepoint_task
    ON sync_task_savepoint (task_id, created_at DESC);
