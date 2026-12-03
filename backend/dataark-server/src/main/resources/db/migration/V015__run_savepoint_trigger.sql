-- B18：运行状态自动收敛 / B03 保存点登记的准备
--
-- savepoint_trigger_id：Flink 停止并保存点的异步操作 id。
-- B14 里停止时可能超时（保存点还在写），只把 triggerId 留在审计文本里是不够的——
-- 自动巡检必须能凭它继续查询 operation.location 把路径补回来。
-- 存成独立列而不是塞进 message：message 是给人看的摘要，结构化的东西不该往里面挤。

ALTER TABLE sync_task_run ADD COLUMN savepoint_trigger_id TEXT;
