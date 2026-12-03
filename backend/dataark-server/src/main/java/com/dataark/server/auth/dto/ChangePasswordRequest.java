package com.dataark.server.auth.dto;

import jakarta.validation.constraints.NotBlank;

/** 修改密码请求。 */
public record ChangePasswordRequest(
        @NotBlank(message = "原密码不能为空") String oldPassword,
        @NotBlank(message = "新密码不能为空") String newPassword) {
}
