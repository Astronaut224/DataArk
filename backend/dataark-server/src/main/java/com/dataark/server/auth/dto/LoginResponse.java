package com.dataark.server.auth.dto;

import com.dataark.server.auth.AuthUser;
import java.time.Instant;

/**
 * 登录响应。
 *
 * <p>{@code token} 只在这里出现一次；服务端**不落库**（内存会话），登出即失效。
 *
 * @param expiresAt 过期时间，前端据此提前提示重新登录
 */
public record LoginResponse(String token, Instant expiresAt, AuthUser.UserView user) {
}
