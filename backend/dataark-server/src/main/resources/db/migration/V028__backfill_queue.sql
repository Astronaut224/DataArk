-- 2026-12-03：补数作业排队（同一任务可按顺序排多个表）
--
-- 原来 ux_backfill_job_active 限制「同一任务只能有一条 PLANNED/RUNNING」，
-- 结果多张表只能一张一张等：建一个跑完，再建下一个。
--
-- 现在改成：PLANNED 可以有多条（排队），RUNNING 仍然只允许一条。
-- 队列按 created_at 先来先跑，由 BackfillQueueScheduler 推进；
-- 前一个作业结束（成功/失败/取消）后自动拉起下一个。
DROP INDEX IF EXISTS ux_backfill_job_active;

CREATE UNIQUE INDEX IF NOT EXISTS ux_backfill_job_running
    ON sync_backfill_job (task_id)
    WHERE status = 'RUNNING';

-- 队列推进要按 (任务, 状态, 创建时间) 找队首
CREATE INDEX IF NOT EXISTS ix_backfill_job_queue
    ON sync_backfill_job (task_id, status, created_at);
