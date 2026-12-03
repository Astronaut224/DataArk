-- B01：运行状态新增 QUEUED（集群 slot 不足时排队等待），并记录本次运行占用的并行度。
-- SQLite 无法修改已有 CHECK 约束，因此重建表：建新表 → 复制数据 → 删旧表 → 改名 → 重建索引。
--
-- parallelism 的用途：容量评估要算「平台已占用多少 slot」。
-- 旧数据没有这一列，默认 1（历史 run 多为单并行度，且旧记录已结束，不影响当前容量计算）。

CREATE TABLE sync_task_run_new (
    id              TEXT PRIMARY KEY,
    task_id         TEXT NOT NULL,
    task_version    INTEGER NOT NULL,
    job_id          TEXT,
    status          TEXT NOT NULL CHECK (status IN
                        ('QUEUED', 'SUBMITTING', 'RUNNING', 'STOPPING', 'STOPPED', 'CANCELED', 'FAILED', 'FINISHED')),
    trigger         TEXT NOT NULL CHECK (trigger IN ('SUBMIT', 'RESUME')),
    parallelism     INTEGER NOT NULL DEFAULT 1,
    savepoint_path  TEXT,
    message         TEXT,
    created_at      TEXT NOT NULL,
    started_at      TEXT,
    ended_at        TEXT,
    updated_at      TEXT NOT NULL,
    FOREIGN KEY (task_id) REFERENCES sync_task (id) ON DELETE CASCADE
);

INSERT INTO sync_task_run_new (id, task_id, task_version, job_id, status, trigger, parallelism,
                               savepoint_path, message, created_at, started_at, ended_at, updated_at)
SELECT id, task_id, task_version, job_id, status, trigger, 1,
       savepoint_path, message, created_at, started_at, ended_at, updated_at
  FROM sync_task_run;

DROP TABLE sync_task_run;
ALTER TABLE sync_task_run_new RENAME TO sync_task_run;

CREATE INDEX IF NOT EXISTS ix_sync_task_run_task ON sync_task_run (task_id, created_at DESC);

-- 活跃 run 唯一：排队中的也占位（同一任务不允许「一个在跑 + 一个在排队」）
CREATE UNIQUE INDEX IF NOT EXISTS ux_sync_task_run_active
    ON sync_task_run (task_id)
    WHERE status IN ('QUEUED', 'SUBMITTING', 'RUNNING', 'STOPPING');

-- 排队推进按「先来先服务」扫描
CREATE INDEX IF NOT EXISTS ix_sync_task_run_queue
    ON sync_task_run (status, created_at)
    WHERE status = 'QUEUED';
