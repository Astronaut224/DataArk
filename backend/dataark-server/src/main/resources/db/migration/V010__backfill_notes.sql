-- B20 修正：把「作业说明」与「执行状态」分开
--
-- 真实 E2E 发现：补数联动时构造的说明（覆盖 N 个键 / 多余键补不了）写在 message 上，
-- 但执行完成后 finish() 会把 message 改写成「全部成功：N 片」，说明因此永久丢失，
-- 用户再也看不到「这次补数覆盖了什么、什么没修」。
--
-- 结论：message 只表达执行状态；说明必须是独立字段，且**执行期不被覆盖**。

ALTER TABLE sync_backfill_job ADD COLUMN notes TEXT;
