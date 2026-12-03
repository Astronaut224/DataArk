package com.dataark.server.common.api;

/**
 * 业务错误码。
 *
 * <p>HTTP 状态与错误码分开：HTTP 表达传输语义，{@code code} 表达业务语义，前端据此决定提示方式。
 * 新增错误码时同步更新 {@code docs/API.md}。
 */
public final class ErrorCodes {

    public static final String VALIDATION_FAILED = "VALIDATION_FAILED";
    public static final String BAD_REQUEST = "BAD_REQUEST";
    public static final String METHOD_NOT_ALLOWED = "METHOD_NOT_ALLOWED";
    public static final String UNSUPPORTED_MEDIA_TYPE = "UNSUPPORTED_MEDIA_TYPE";
    public static final String PAYLOAD_TOO_LARGE = "PAYLOAD_TOO_LARGE";
    public static final String NOT_FOUND = "NOT_FOUND";
    public static final String CONFLICT = "CONFLICT";
    public static final String UNAUTHORIZED = "UNAUTHORIZED";
    public static final String FORBIDDEN = "FORBIDDEN";
    public static final String MASTER_KEY_MISSING = "MASTER_KEY_MISSING";
    public static final String SECRET_DECRYPT_FAILED = "SECRET_DECRYPT_FAILED";
    public static final String METADATA_READ_FAILED = "METADATA_READ_FAILED";
    /** 只读查询执行失败（SQL 语法错、超时、远端断开等）。 */
    public static final String QUERY_FAILED = "QUERY_FAILED";
    /** 查询并发已满：明确拒绝而不是排队，避免浏览器长时间空等。 */
    public static final String QUERY_BUSY = "QUERY_BUSY";
    public static final String ENGINE_CALL_FAILED = "ENGINE_CALL_FAILED";
    public static final String INTERNAL_ERROR = "INTERNAL_ERROR";

    private ErrorCodes() {
    }
}
