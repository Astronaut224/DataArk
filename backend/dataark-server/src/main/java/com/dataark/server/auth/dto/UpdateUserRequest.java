package com.dataark.server.auth.dto;

/**
 * 用户管理 PATCH 请求：**只提交要改的字段**（null 表示不改）。
 *
 * <p>为什么用包装类型而不是基本类型：{@code Boolean enabled} 能区分"没传"（null）与"改成 false"，
 * 用 {@code boolean} 的话，"只改角色"的请求会被误读成"顺便把账号停用"。
 *
 * @param ssoLoginAllowed 是否允许通过统一登录进入（白名单闸门）
 */
public record UpdateUserRequest(
        String displayName,
        String role,
        Boolean enabled,
        Boolean ssoLoginAllowed) {
}
