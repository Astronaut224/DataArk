-- B11 审计查询：为筛选与排序补索引
--
-- sync_audit_log 从 T002 起只写不读，唯一的索引是 (object_type, object_id)。
-- 接上查询接口后有三类真实访问路径，必须各自有索引，否则数据一多就是全表扫：
--   1. 按时间倒序翻页           → (created_at, id)
--   2. 按操作者/动作过滤 + 时间  → (actor, created_at) / (action, created_at)
--
-- 说明：SQLite 的 created_at 以固定宽度 ISO-8601 文本存储（见 AuditTimestamps），
-- 字典序与时间序一致，因此 (created_at, id) 既能支撑范围过滤也能支撑排序。

CREATE INDEX IF NOT EXISTS ix_sync_audit_log_created ON sync_audit_log (created_at, id);

CREATE INDEX IF NOT EXISTS ix_sync_audit_log_actor ON sync_audit_log (actor, created_at);

CREATE INDEX IF NOT EXISTS ix_sync_audit_log_action ON sync_audit_log (action, created_at);
