-- S1 方案 A（ADR-0062）：每作业专属 Flink 集群的实例台账。
--
-- 为什么必须落库：
--   1) 平台重启后要能回答"我起过几套集群、它们还活着吗、绑的是哪个任务版本"，
--      只放内存会导致重启后**重复创建**（资源泄漏）或把孤儿进程当成不存在；
--   2) 容量准入要按"当前占用"判定，必须有持久化的权威计数；
--   3) 销毁前的日志/诊断信息要能追溯（state_dir 指向保留目录）。
--
-- 状态语义见 ClusterStatus：LOST（记录在但探测不到）与 DESTROYED（主动销毁且已回收）
-- 刻意分开，排障时必须能区分"正常回收"与"孤儿进程"。

CREATE TABLE engine_cluster_instance (
    id            TEXT    PRIMARY KEY,
    task_id       TEXT    NOT NULL,
    task_version  INTEGER NOT NULL,
    run_id        TEXT,
    -- PROVISIONING / RUNNING / STOPPING / DESTROYED / LOST / FAILED
    status        TEXT    NOT NULL,
    rest_url      TEXT    NOT NULL,
    rest_port     INTEGER NOT NULL,
    rpc_port      INTEGER NOT NULL,
    -- 进程号：平台重启后据此判断"还活着"并接管或回收
    jm_pid        INTEGER NOT NULL DEFAULT 0,
    tm_pid        INTEGER NOT NULL DEFAULT 0,
    state_dir     TEXT    NOT NULL,
    jm_memory_mb  INTEGER NOT NULL,
    tm_memory_mb  INTEGER NOT NULL,
    slots         INTEGER NOT NULL,
    last_error    TEXT,
    created_at    TEXT    NOT NULL,
    updated_at    TEXT    NOT NULL
);

CREATE INDEX idx_engine_cluster_status ON engine_cluster_instance(status);
CREATE INDEX idx_engine_cluster_task ON engine_cluster_instance(task_id, task_version);
CREATE INDEX idx_engine_cluster_run ON engine_cluster_instance(run_id);
