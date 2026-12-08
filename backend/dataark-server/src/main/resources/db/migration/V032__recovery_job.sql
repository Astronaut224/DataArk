-- 2026-12-08：JM 重建后的作业恢复（ADR-0057 / 台账 B69）——第二块：恢复会话
--
-- 为什么分「会话」与「明细」两张表：
--   一键恢复是"人点一次、系统跑一批"的动作。会话记录这一批的总体结果（谁点的、多少成功/失败/
--   需要人决定），明细记录每个任务用了哪个恢复源、提交出了哪条 run。两者生命周期不同：
--   会话会结束，明细要长期留着回答"当时这个表是怎么恢复的"。
--
-- 为什么状态里有 PENDING：
--   ADR-0057 的 DDL 草案只列了 RUNNING/COMPLETED/FAILED/INTERRUPTED，但实现沿用 B29/B04 的
--   「先计划、后执行」两步——创建会话**一行作业都不提交**，必须再点一次 start。
--   所以补一个 PENDING 态；这不是设计漂移，而是把"确认"这一步显式化（决策 1）。
--
-- 为什么用常量表达式 + 部分唯一索引做「单会话」约束：
--   ops 动作不应该出现两个并行会话（两个线程抢同一批任务、进度互相覆盖）。
--   在库层面挡住比在代码里 if 判断可靠：并发创建时第二条直接失败，而不是两个都以为自己赢了。
--   实测（SQLite 3.45）常量表达式部分索引可用：第二条未结束会话被拒，前一条结束后可再建。
CREATE TABLE IF NOT EXISTS sync_recovery_job (
    id          TEXT PRIMARY KEY,
    status      TEXT NOT NULL CHECK (status IN
                    ('PENDING', 'RUNNING', 'COMPLETED', 'CANCELED', 'INTERRUPTED')),
    -- 目前只有 CHECKPOINT_FIRST（ADR-0057 决策 2 的三级顺序）。
    -- 留一列而不是写死，是为了 B1 实测后如果 checkpoint 不可用，能记录实际生效的策略。
    strategy    TEXT NOT NULL,
    total       INTEGER NOT NULL,
    succeeded   INTEGER NOT NULL DEFAULT 0,
    failed      INTEGER NOT NULL DEFAULT 0,
    skipped     INTEGER NOT NULL DEFAULT 0,
    actor       TEXT,
    message     TEXT,
    created_at  TEXT NOT NULL,
    started_at  TEXT,
    ended_at    TEXT
);

CREATE UNIQUE INDEX IF NOT EXISTS ux_sync_recovery_job_unfinished
    ON sync_recovery_job ((1))
    WHERE status IN ('PENDING', 'RUNNING');

CREATE TABLE IF NOT EXISTS sync_recovery_item (
    id           INTEGER PRIMARY KEY AUTOINCREMENT,
    job_id       TEXT    NOT NULL,
    task_id      TEXT    NOT NULL,
    -- 任务名在这里是**快照**：任务后来改名/删除，历史会话仍能对上是哪个表
    task_name    TEXT    NOT NULL,
    lost_run_id  TEXT    NOT NULL,
    source       TEXT    NOT NULL CHECK (source IN
                     ('CHECKPOINT', 'SAVEPOINT', 'FULL_RESTART', 'NONE')),
    source_path  TEXT,
    -- 计划时任务的版本。执行前会与当时的 current_version 比对，不一致就不提交（见 RecoveryService）
    task_version INTEGER NOT NULL,
    status       TEXT    NOT NULL CHECK (status IN
                     ('PENDING', 'SUBMITTED', 'QUEUED', 'SKIPPED', 'FAILED', 'NEED_DECISION')),
    run_after    TEXT,
    message      TEXT,
    settled_at   TEXT,
    FOREIGN KEY (job_id) REFERENCES sync_recovery_job (id) ON DELETE CASCADE,
    FOREIGN KEY (task_id) REFERENCES sync_task (id) ON DELETE CASCADE,
    FOREIGN KEY (lost_run_id) REFERENCES sync_task_run (id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS ix_sync_recovery_item_job ON sync_recovery_item (job_id, status);

-- 补数守卫要用：某个任务是否还有「等待恢复」的明细（B69 决策 5）
CREATE INDEX IF NOT EXISTS ix_sync_recovery_item_task ON sync_recovery_item (task_id, status);
