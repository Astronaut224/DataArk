-- B18：「暂停实时 → 补数 → 恢复」编排
--
-- 为什么需要这张表：没有 sequence 列的任务不允许实时与补数并发写（ADR-0014 实测会回退），
-- 过去用户只能手工串三步（停 run → 建补数 → 恢复），漏一步就会留下"同步一直停着"或
-- "补数和实时同时写导致数据回退"。
--
-- 编排必须可恢复：进程重启后未完成的编排要能从 status 继续推进，
-- 所以状态、涉及的 run/补数 id、以及暂停时拿到的保存点路径都要落库。

CREATE TABLE sync_task_orchestration (
    id                TEXT PRIMARY KEY,
    task_id           TEXT NOT NULL,
    task_version      INTEGER NOT NULL,
    status            TEXT NOT NULL CHECK (status IN (
                          'PENDING', 'PAUSING', 'PAUSED', 'BACKFILLING', 'BACKFILL_DONE',
                          'RESUMING', 'SUCCEEDED', 'FAILED_BACKFILL', 'FAILED_RESUME', 'CANCELED')),
    -- 补数参数（JSON，原样保存创建时的请求；改参数必须新建编排，保证可追溯）
    request_json      TEXT NOT NULL,
    -- 暂停的是哪一个 run（停止前记下，便于排障）
    paused_run_id     TEXT,
    -- 暂停时获取的保存点路径：恢复优先用它，避免重新做全量快照
    savepoint_path    TEXT,
    -- 补数作业 id 与恢复产生的 run id
    backfill_job_id   TEXT,
    resume_run_id     TEXT,
    message           TEXT,
    -- 失败补偿是否已尝试（避免每轮巡检反复恢复）
    compensation_tried INTEGER NOT NULL DEFAULT 0,
    created_at        TEXT NOT NULL,
    updated_at        TEXT NOT NULL,
    finished_at       TEXT,
    FOREIGN KEY (task_id) REFERENCES sync_task (id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS ix_sync_task_orchestration_task
    ON sync_task_orchestration (task_id, created_at DESC);

-- 同一任务同时只允许一个未结束的编排（部分唯一索引：终态不占位）
CREATE UNIQUE INDEX IF NOT EXISTS ux_sync_task_orchestration_active
    ON sync_task_orchestration (task_id)
    WHERE status IN ('PENDING', 'PAUSING', 'PAUSED', 'BACKFILLING', 'BACKFILL_DONE', 'RESUMING');
