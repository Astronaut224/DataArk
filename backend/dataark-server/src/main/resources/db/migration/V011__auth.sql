-- B12：登录鉴权
--
-- 设计要点：
--   1. 只存 BCrypt 哈希，**不存明文、不可逆**；
--   2. failed_attempts / locked_until 用于登录失败锁定（暴力破解的第一道拦阻，见 ADR-0020）；
--   3. 会话不落库：平台是单实例，会话保存在内存并带 TTL，重启即全部失效。
--      这是有意的取舍：避免会话表变成第二套需要备份与清理的状态。

CREATE TABLE sync_user (
    id              TEXT PRIMARY KEY,
    username        TEXT NOT NULL,
    display_name    TEXT,
    password_hash   TEXT NOT NULL,
    role            TEXT NOT NULL CHECK (role IN ('ADMIN', 'OPERATOR', 'VIEWER')),
    enabled         INTEGER NOT NULL DEFAULT 1,
    failed_attempts INTEGER NOT NULL DEFAULT 0,
    locked_until    TEXT,
    last_login_at   TEXT,
    created_at      TEXT NOT NULL,
    updated_at      TEXT NOT NULL
);

CREATE UNIQUE INDEX ux_sync_user_username ON sync_user (username);
