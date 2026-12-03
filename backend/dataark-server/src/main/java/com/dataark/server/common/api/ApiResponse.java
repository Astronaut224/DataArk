package com.dataark.server.common.api;

import java.util.Map;

/**
 * 全站统一响应包装：{@code code / message / data / traceId / errors}。
 *
 * <p>约定（见 docs/API.md）：
 * <ul>
 *   <li>{@code code = "OK"} 表示业务成功；错误码见 {@link ErrorCodes}；</li>
 *   <li>{@code traceId} 与响应头 {@code X-Trace-Id} 保持一致，便于日志与前端联调定位；</li>
 *   <li>{@code errors} 仅在参数校验失败时出现（字段名 → 可读原因）。</li>
 * </ul>
 *
 * @param code    机器可读的业务码
 * @param message 面向人的简短说明，不包含堆栈或敏感信息
 * @param data    业务数据，失败时为 {@code null}
 * @param traceId 本次请求的追踪号
 * @param errors  字段级校验错误，无错误时为 {@code null}（JSON 中省略）
 * @param <T>     业务数据类型
 */
public record ApiResponse<T>(String code, String message, T data, String traceId, Map<String, String> errors) {

    public static final String CODE_OK = "OK";
    public static final String MESSAGE_OK = "ok";

    public static <T> ApiResponse<T> ok(T data, String traceId) {
        return new ApiResponse<>(CODE_OK, MESSAGE_OK, data, traceId, null);
    }

    public static <T> ApiResponse<T> failure(
            String code, String message, String traceId, Map<String, String> errors) {
        return new ApiResponse<>(code, message, null, traceId, errors);
    }
}
