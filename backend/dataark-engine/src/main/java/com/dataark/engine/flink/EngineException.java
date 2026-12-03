package com.dataark.engine.flink;

/**
 * 引擎交互失败（CLI 非零退出、REST 非 2xx、响应解析失败）。
 *
 * <p>消息中不包含 Flink 原始响应体全文，避免把集群内部细节透出到上层界面；
 * 需要排查时使用 {@link #statusCode()} 与 traceId 对照服务端日志。
 */
public class EngineException extends RuntimeException {

    private final int statusCode;

    public EngineException(String message, int statusCode, Throwable cause) {
        super(message, cause);
        this.statusCode = statusCode;
    }

    public EngineException(String message) {
        this(message, 0, null);
    }

    /** HTTP 状态码；非 HTTP 错误（CLI 失败等）为 0。 */
    public int statusCode() {
        return statusCode;
    }
}
