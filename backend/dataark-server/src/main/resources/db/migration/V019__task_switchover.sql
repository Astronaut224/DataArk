-- B04：配置升级「先起后停」切换（消除升级窗口内的同步空窗）
--
-- 背景：为防止两个作业写同一张 Doris 表，平台用「同一任务最多一个活跃 run」的**部分唯一索引**
-- 兜底，于是升级配置只能「先停再起」——窗口内该表停止同步，对时效敏感的表不可接受。
--
-- 做法：新版本**先起**，旧作业继续跑；等新作业稳定一段（settle 窗口）后再优雅停止旧作业。
-- 数据安全前提：只有配置了 sequence 列的任务允许（ADR-0013/0014 实测：无 sequence 时
-- 迟到的旧值会覆盖新值），由服务层强制校验。
--
-- 为了不让「双跑」破坏原有不变量，`sync_task_run` 增加 switchover_id 标记列：
--   * 普通活跃 run（switchover_id 为 NULL）：每任务仍然最多一个（原索引语义不变）；
--   * 由切换产生的新 run 带标记：不占那个唯一位置，因此可以与旧 run 并存；
--   * 一条切换最多产生一个 run（switchover_id 唯一）。
-- 切换成功/中止后清掉新 run 的标记，恢复「每任务一个活跃 run」的原有约定。

ALTER TABLE sync_task_run ADD COLUMN switchover_id TEXT;

DROP INDEX IF EXISTS ux_sync_task_run_active;
CREATE UNIQUE INDEX ux_sync_task_run_active
    ON sync_task_run (task_id)
    WHERE status IN ('QUEUED', 'SUBMITTING', 'RUNNING', 'STOPPING') AND switchover_id IS NULL;

-- 一条切换最多产生一个 run（防并发确认产生两个新作业）
CREATE UNIQUE INDEX ux_sync_task_run_switchover
    ON sync_task_run (switchover_id)
    WHERE switchover_id IS NOT NULL;

CREATE TABLE IF NOT EXISTS sync_task_switchover (
    id                TEXT PRIMARY KEY,
    task_id           TEXT NOT NULL,
    -- 切换到的版本（= 创建时的 current_version，必须高于旧 run 的版本）
    task_version      INTEGER NOT NULL,
    -- 继续运行的旧作业；切换成功前**不会**停它
    previous_run_id   TEXT NOT NULL,
    new_run_id        TEXT,
    status            TEXT NOT NULL CHECK (status IN (
                          'PENDING', 'STARTING_NEW', 'RUNNING_BOTH', 'DRAINING_OLD',
                          'SUCCEEDED', 'ABORTED', 'FAILED')),
    -- 新作业稳定多久后才停旧作业（秒）
    settle_seconds    INTEGER NOT NULL,
    -- 新作业进入 RUNNING 的时间点 + settle_seconds；到点才允许停旧作业
    settle_until      TEXT,
    -- 开始停旧作业后的截止时间；超过仍未停干净则判 FAILED（两个作业同时在跑，需要人工）
    old_stop_deadline TEXT,
    cancel_requested  INTEGER NOT NULL DEFAULT 0,
    message           TEXT,
    created_at        TEXT NOT NULL,
    updated_at        TEXT NOT NULL,
    finished_at       TEXT,
    FOREIGN KEY (task_id) REFERENCES sync_task (id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS ix_sync_task_switchover_task
    ON sync_task_switchover (task_id, created_at DESC);

-- 同一任务同时只允许一条未结束的切换（终态不占位）
CREATE UNIQUE INDEX IF NOT EXISTS ux_sync_task_switchover_active
    ON sync_task_switchover (task_id)
    WHERE status IN ('PENDING', 'STARTING_NEW', 'RUNNING_BOTH', 'DRAINING_OLD');
