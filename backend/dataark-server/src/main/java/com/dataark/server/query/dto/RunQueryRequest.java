package com.dataark.server.query.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 执行只读 SQL 的请求。
 *
 * @param sql              待执行语句（服务端仍会用 {@code SqlReadOnlyGuard} 校验，不信任前端）
 * @param maxRows          期望返回行数；缺省用平台默认值，超过硬上限按硬上限处理
 * @param timeoutSeconds   期望超时；缺省用平台默认值，超过硬上限按硬上限处理
 */
public record RunQueryRequest(
        @NotBlank(message = "SQL 不能为空")
        @Size(max = 20000, message = "SQL 过长（上限 20000 字符）")
        String sql,
        Integer maxRows,
        Integer timeoutSeconds) {
}
