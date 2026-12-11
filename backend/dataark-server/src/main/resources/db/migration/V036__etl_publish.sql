-- GL7（P5 §6.3）：ETL 规则变更的发布决策与"混合口径"标记。
--
-- 为什么必须有：
--   规则变化时，用户必须**明确选择**存量数据怎么处理（仅增量 / 范围重算 / 全量重算 / 暂不发布），
--   而不是"保存了就悄悄生效"。同时系统要能长期回答两个问题：
--     1) 这个任务现在是不是处于"新旧口径混用"状态？
--     2) 某次变更当时是谁、按什么策略发布的？
--   这两件事都不能靠"保存时间"推断（§6.3.3：旧记录在新规则发布后一旦 UPDATE 就会按新规则重加工）。
--
-- 设计：历史表 append-only + 状态表一行一任务。
--   不加列到 sync_task / sync_task_version，避免波及既有读写点（旧数据天然是"没有发布记录"）。

CREATE TABLE sync_task_etl_publish (
    id             TEXT    PRIMARY KEY,
    task_id        TEXT    NOT NULL,
    -- 决策针对哪个版本（该版本不可变，故 id 就是稳定引用）
    task_version   INTEGER NOT NULL,
    -- INCREMENTAL_ONLY / RANGE_RECOMPUTE / FULL_RECOMPUTE / HOLD
    strategy       TEXT    NOT NULL,
    -- 范围重算的边界（仅 RANGE_RECOMPUTE 使用）
    range_column   TEXT,
    range_start    TEXT,
    range_end      TEXT,
    -- 本次变更的人话摘要（由 diff 生成，例如"过滤条件收紧：3 张表的 predicate 变化"）
    change_summary TEXT,
    -- NONE / HIGH：filter、主键、sequence、删除语义变更属高风险（§6.3.4）
    risk_level     TEXT    NOT NULL,
    risk_acknowledged INTEGER NOT NULL DEFAULT 0,
    -- 该决策是否让任务进入混合口径
    mixed_rules    INTEGER NOT NULL DEFAULT 0,
    -- 重算对应的补数作业（执行状态就从这张作业表读，不重复存）
    backfill_job_id TEXT,
    note           TEXT,
    decided_by     TEXT,
    decided_at     TEXT    NOT NULL
);

CREATE INDEX idx_task_etl_publish_task ON sync_task_etl_publish(task_id, decided_at);

-- 当前"混合口径"状态：一行一任务。
-- 语义：mixed_rules=1 表示目标端同时存在按不同规则加工过的数据，
--       界面必须常驻提示，直到用户完成全量重算或明确接受（§6.3.2）。
CREATE TABLE sync_task_etl_state (
    task_id        TEXT PRIMARY KEY,
    mixed_rules    INTEGER NOT NULL DEFAULT 0,
    mixed_since_version INTEGER,
    mixed_since_at TEXT,
    mixed_reason   TEXT,
    updated_at     TEXT NOT NULL
);
