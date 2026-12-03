package com.dataark.server.auth.dto;

import jakarta.validation.constraints.NotBlank;

/** 新建用户请求（仅 ADMIN）。 */
public record CreateUserRequest(
        @NotBlank(message = "用户名不能为空") String username,
        String displayName,
        @NotBlank(message = "密码不能为空") String password,
        @NotBlank(message = "角色不能为空") String role) {
}
