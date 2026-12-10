-- 统一登录（SSO）的界面可配置项（P1）
--
-- 设计要点（为什么是这个形状）：
--
-- 1. **非稀疏单行**：id 固定为 'sso'，所有业务字段都显式落库，即使值等于默认值。
--    不能照搬 engine_setting 的「只存与默认值不同的项」——那条约定与「界面关闭即锁定」互斥：
--    enabled 默认 false，管理员点关闭写入的 false 等于默认值、该行会被删，
--    于是回落环境变量又把它打开。这里用 `ui_saved_at` 显式表达「界面存过」，
--    只要它非空，**一切以界面为准**，不再看环境变量。
--
-- 2. **PSK 加密存储**：只存密文 + nonce + keyId，与数据源密码同一把主密钥（AAD 用不同 scope 隔离，
--    见 SecretCipher）。界面上永远不回显明文，只回「已配置/未配置」。
--
-- 3. **updated_by / updated_at / ui_saved_at 分开**：前两个是"最后改动"，
--    ui_saved_at 是"界面是否已接管配置"的开关，语义不同，不能合并。
--
-- 4. 限流参数**不**进这张表：它们是防护参数，不是业务配置，运维改环境变量即可，
--    放进界面反而容易被调成不安全的值。

CREATE TABLE IF NOT EXISTS sso_setting (
    id                   TEXT PRIMARY KEY,
    enabled              INTEGER NOT NULL,
    verify_url           TEXT,
    psk_ciphertext       TEXT,
    psk_nonce            TEXT,
    psk_key_id           TEXT,
    auto_provision       INTEGER NOT NULL,
    default_landing_path TEXT NOT NULL,
    updated_by           TEXT,
    updated_at           TEXT NOT NULL,
    ui_saved_at          TEXT NOT NULL
);
