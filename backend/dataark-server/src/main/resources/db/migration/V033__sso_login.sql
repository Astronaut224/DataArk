-- 统一登录（SSO）所需的两个账号属性
--
-- 为什么是两列而不是一张绑定表：
--   * 本方案按「本地账号 + 显式放行」建模，不需要外部主体标识（那是 P1、且依赖对方 claims 契约，见
--     docs/SSO-INTEGRATION-PLAN.md U1）。一列布尔就够表达"这个账号允许用统一登录进入"；
--   * source 只记录"这个账号是怎么来的"，用于把 SSO 自动建的影子账号与人建的区分开——
--     否则半年后没人敢清理用户表（docs/SSO-P0-TASKS.md §6.10）。
--
-- 存量行：sso_login_allowed=0、source='password'。
--   这正是要的：升级后既有账号（含 bootstrap 的 admin）**默认不能免登**，必须由管理员显式放行。
--   反过来（默认放行）会让两台系统的用户名撞名直接变成权限泄漏（方案 §6.6.1）。

ALTER TABLE sync_user ADD COLUMN sso_login_allowed INTEGER NOT NULL DEFAULT 0;
ALTER TABLE sync_user ADD COLUMN source TEXT NOT NULL DEFAULT 'password';
