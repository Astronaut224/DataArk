package com.dataark.server.datasource.dto;

import com.dataark.server.datasource.DataSourceType;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * 新建数据源请求。
 *
 * <p>{@code password} 只写不读：任何响应都不会回传该字段，编辑时留空表示不修改。
 */
public record CreateDataSourceRequest(
        @NotBlank(message = "名称不能为空") @Size(max = 100, message = "名称不能超过 100 个字符") String name,
        @NotNull(message = "类型不能为空") DataSourceType type,
        @NotBlank(message = "主机不能为空") @Size(max = 253, message = "主机长度不合法") String host,
        Integer port,
        Integer httpPort,
        @Size(max = 64, message = "库名不能超过 64 个字符") String database,
        @NotBlank(message = "账号不能为空") @Size(max = 100, message = "账号不能超过 100 个字符") String username,
        @NotBlank(message = "密码不能为空") @Size(max = 256, message = "密码长度不合法") String password,
        @Size(max = 500, message = "备注不能超过 500 个字符") String description,
        @Size(max = 64, message = "时区不能超过 64 个字符") String timeZone,
        @Size(max = 16, message = "快照加锁策略不合法") String snapshotLockingMode) {
}
