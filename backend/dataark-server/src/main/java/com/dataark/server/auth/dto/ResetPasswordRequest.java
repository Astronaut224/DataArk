package com.dataark.server.auth.dto;

/**
 * 管理员重置他人密码请求。
 *
 * <p>与"改自己密码"（{@link ChangePasswordRequest}）分开：那个需要原密码，这个不需要，
 * 因此**只能 ADMIN 调**，并且成功后要踢掉该用户的全部会话。
 */
public record ResetPasswordRequest(String newPassword) {
}
