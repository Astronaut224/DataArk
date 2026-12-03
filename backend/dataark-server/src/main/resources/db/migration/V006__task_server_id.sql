-- B06：server-id 改为任务级权威字段，并由数据库保证唯一。
--
-- 背景：T005 用「任务名哈希派生」生成 server-id，1000 个桶里装几十个任务必然碰撞
-- （实测在集成测试中触发 409）。MySQL CDC 的 server-id 在同一实例上必须唯一，
-- 因此把分配结果落到 sync_task 上并加唯一索引——冲突从「概率问题」变成「不可能」。
--
-- 兼容：历史行的 server_id 先留空，由应用启动时的补齐逻辑按各任务当前版本的
-- spec_json 回填（见 ServerIdInitializer）；唯一索引只约束非空值。

ALTER TABLE sync_task ADD COLUMN server_id TEXT;

CREATE UNIQUE INDEX IF NOT EXISTS ux_sync_task_server_id
    ON sync_task (server_id)
    WHERE server_id IS NOT NULL;
