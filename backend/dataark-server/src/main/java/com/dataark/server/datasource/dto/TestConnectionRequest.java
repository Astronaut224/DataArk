package com.dataark.server.datasource.dto;

import com.dataark.server.datasource.DataSourceType;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * 使用临时连接信息测试（不落库），用于“保存前先验证”。
 */
public record TestConnectionRequest(
        @NotNull(message = "类型不能为空") DataSourceType type,
        @NotBlank(message = "主机不能为空") @Size(max = 253, message = "主机长度不合法") String host,
        Integer port,
        Integer httpPort,
        @Size(max = 64, message = "库名不能超过 64 个字符") String database,
        @NotBlank(message = "账号不能为空") @Size(max = 100, message = "账号不能超过 100 个字符") String username,
        @NotBlank(message = "密码不能为空") @Size(max = 256, message = "密码长度不合法") String password,
        @Size(max = 16, message = "快照加锁策略不合法") String snapshotLockingMode) {
}
