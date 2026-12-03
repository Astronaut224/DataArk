-- B16：排队顺序改用显式序号列
--
-- 原先 findQueued() 用 "ORDER BY rowid" —— rowid 是 SQLite 的实现细节，
-- 换库（PostgreSQL/MySQL）直接失效，而且 VACUUM/重建后顺序并不保证稳定。
-- 排队顺序是业务语义（先来先服务），必须自己维护，不能依赖存储引擎的隐含列。
--
-- 语义：只在 QUEUED 时有值；出队/终结后保留（便于事后排查"它当初排第几"）。

ALTER TABLE sync_task_run ADD COLUMN queue_seq INTEGER;

CREATE INDEX IF NOT EXISTS ix_sync_task_run_queue
    ON sync_task_run (status, queue_seq);
