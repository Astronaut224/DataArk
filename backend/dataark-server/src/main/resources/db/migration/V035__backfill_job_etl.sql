-- P3：补数作业的 ETL 绑定（不可变快照）。
--
-- 为什么单独一张表：
--   1) 旧作业没有这一行 ⇒ 天然表示"非 ETL 补数"，向下兼容不需要回填数据；
--   2) 绑定信息是"创建时固化、执行期只读"的快照，语义上独立；
--   3) 不给 sync_backfill_job（24 列）加列，避免波及所有读取/插入点。
CREATE TABLE sync_backfill_job_etl (
    job_id          TEXT PRIMARY KEY,
    task_version    INTEGER NOT NULL,
    rules_version   INTEGER NOT NULL,
    -- spec_json 的 SHA-256 前 16 位：续跑前比对，防止"版本被换掉"
    snapshot_hash   TEXT    NOT NULL,
    -- [{sinkColumn, mysqlText}]：MysqlRenderer 产出的表达式，执行期原样使用
    projection_json TEXT    NOT NULL,
    -- 行过滤（MySQL 方言）；NULL = 无过滤
    filter_sql      TEXT,
    created_at      TEXT    NOT NULL,
    FOREIGN KEY (job_id) REFERENCES sync_backfill_job(id) ON DELETE CASCADE
);
