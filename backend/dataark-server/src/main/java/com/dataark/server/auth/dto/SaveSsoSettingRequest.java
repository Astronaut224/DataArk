package com.dataark.server.auth.dto;

/**
 * 保存统一登录设置。
 *
 * <p>三种密钥语义，靠两个字段区分：
 * <ul>
 *   <li>{@code psk} 非空 → 保存/轮换为新值；</li>
 *   <li>{@code psk} 为空且 {@code clearPsk=false} → **保持原密钥**（界面上那句"留空保持"）；</li>
 *   <li>{@code clearPsk=true} → 清除密钥（此后 SSO 不可用，直到重新录入）。</li>
 * </ul>
 *
 * <p>用包装类型（Boolean）区分"没传"与"传了 false"，避免"只改密钥"的请求顺手把开关关掉。
 */
public record SaveSsoSettingRequest(
        Boolean enabled,
        String verifyUrl,
        String psk,
        Boolean clearPsk,
        Boolean autoProvision,
        String defaultLandingPath) {
}
