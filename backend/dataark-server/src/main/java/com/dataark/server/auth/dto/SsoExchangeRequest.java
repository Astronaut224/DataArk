package com.dataark.server.auth.dto;

/**
 * 统一登录换票请求。
 *
 * <p>故意**不加** {@code @NotBlank}：缺 ticket 时希望返回业务码 {@code SSO_TICKET_MISSING}
 * （由验票客户端判定），而不是参数校验的通用 {@code VALIDATION_FAILED}——
 * 前端据此显示"请从统一登录入口重新进入"这类可操作提示。
 */
public record SsoExchangeRequest(String ticket) {
}
