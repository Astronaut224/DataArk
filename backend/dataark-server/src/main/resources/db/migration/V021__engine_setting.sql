-- 引擎准入策略的运行时覆盖（界面可配）
--
-- 为什么用键值表而不是单行宽表：
--   * 只存「与 application.yml 默认值不同」的项（见 EngineSettingsService 的归一化逻辑），
--     没有覆盖行就代表跟随配置文件，运维改 yml 依然生效；
--   * 以后新增可配项不需要再加列（SQLite 的 ALTER 能力有限，加列要重建表）。
--
-- 约束：
--   1. setting_key 用稳定的短标识（slot-budget / min-free-memory-mb / ...），不要用类名或下标；
--   2. setting_value 一律以文本存储，解析失败按「无覆盖」处理并在日志里告警，
--      不能因为一行脏数据让整个平台拒绝启动（配置可修，平台不能挂）；
--   3. 写入必须留 updated_by：谁把并行度上限调大的，审计要能回答。

CREATE TABLE engine_setting (
    setting_key   TEXT PRIMARY KEY,
    setting_value TEXT NOT NULL,
    updated_by    TEXT,
    updated_at    TEXT NOT NULL
);
