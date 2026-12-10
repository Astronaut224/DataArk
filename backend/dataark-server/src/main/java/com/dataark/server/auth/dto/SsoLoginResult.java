package com.dataark.server.auth.dto;

import com.dataark.server.auth.AuthUser;
import java.time.Instant;

/**
 * 统一登录换票响应。
 *
 * <p>为什么不直接复用 {@link LoginResponse}：多了一个 {@code landingPath}（身份源建议的落地页，
 * 已由服务端归一化为站内相对路径）。**不改**既有的登录契约，避免动前端类型与既有测试——
 * 换票与密码登录"同构但不相同"。
 *
 * @param token       一次性 token，只在本次响应出现（服务端不落库）
 * @param landingPath 服务端归一化后的落地页，前端**只信这个值**，不要自己从 URL 参数决定跳转
 */
public record SsoLoginResult(String token, Instant expiresAt, AuthUser.UserView user, String landingPath) {
}
