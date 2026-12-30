-- 运行时功能开关（运维中心 → 功能开关，界面可配）
--
-- 设计（与 engine_setting 同构，见 ADR-0066）：
--   * 配置文件（dataark.*.enabled）只提供**默认值**；
--   * 本表只保存「与默认值不同」的覆盖项——没有覆盖行就代表跟随配置文件，
--     运维以后改 yml / 环境变量依然生效；
--   * enabled 以 1/0 存储（读取侧兼容 true/false 文本，脏数据按默认值处理并告警）；
--   * 写入必须留 updated_by / updated_at：谁把功能打开的，审计要能回答。
--
-- 约束：
--   1. feature_key 用稳定短标识（当前仅 flink-sql），不要用类名或下标；
--   2. 本表只影响平台自己的能力闸门，不改变已运行作业的生命周期。

CREATE TABLE feature_switch (
    feature_key TEXT PRIMARY KEY,
    enabled     INTEGER NOT NULL,
    updated_by  TEXT,
    updated_at  TEXT NOT NULL
);
