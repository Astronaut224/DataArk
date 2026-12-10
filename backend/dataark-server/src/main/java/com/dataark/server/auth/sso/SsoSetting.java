package com.dataark.server.auth.sso;

import java.time.Instant;

/**
 * 界面保存的统一登录配置（`sso_setting` 的唯一一行）。
 *
 * <p>「非稀疏」是刻意的：所有业务字段都落库，即使值等于默认值。只有 {@code uiSavedAt} 非空，
 * 就代表**界面已接管配置**，此后不再读环境变量——否则"界面把开关关掉"会因为写入的是默认值
 * 而被当成"没配过"，回落环境变量又把它打开。
 *
 * @param pskCiphertext 共享密钥密文；为空表示未配置密钥（界面上显示"未配置"）
 * @param updatedBy     最后修改人（审计展示用）
 * @param uiSavedAt     界面首次保存时间；它存在即表示以界面为准
 */
public record SsoSetting(
        String id,
        boolean enabled,
        String verifyUrl,
        String pskCiphertext,
        String pskNonce,
        String pskKeyId,
        boolean autoProvision,
        String defaultLandingPath,
        String updatedBy,
        Instant updatedAt,
        Instant uiSavedAt) {

    /** 单行表的固定主键。 */
    public static final String SINGLETON_ID = "sso";

    public boolean hasSecret() {
        return pskCiphertext != null && !pskCiphertext.isBlank();
    }
}
