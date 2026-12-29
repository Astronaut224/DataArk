package com.dataark.server.common.api;

import com.dataark.server.common.web.TraceIdFilter;
import jakarta.validation.ConstraintViolationException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * 全局异常处理：把受控异常转换为统一响应包装，并保证未知异常不泄露内部细节。
 *
 * <p>日志中记录完整堆栈（含 traceId），响应中只给业务码与可读信息。
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ApiResponse<Void>> handleApiException(ApiException ex) {
        return ResponseEntity.status(ex.status())
                .body(ApiResponse.failure(ex.code(), ex.getMessage(), traceId(), ex.errors()));
    }

    /**
     * ETL 开关关闭：**403**，不是 400。
     *
     * <p>语义上这是"该环境没开这个能力"，与用户填错配置（400）完全不同，
     * 前端据此决定"隐藏入口"还是"提示改正"。
     */
    @ExceptionHandler(com.dataark.server.task.etl.EtlGate.EtlDisabledException.class)
    public ResponseEntity<ApiResponse<Void>> handleEtlDisabled(
            com.dataark.server.task.etl.EtlGate.EtlDisabledException ex) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(ApiResponse.failure(ErrorCodes.ETL_DISABLED, ex.getMessage(), traceId(), null));
    }

    @ExceptionHandler(com.dataark.server.task.flinksql.FlinkSqlGate.DisabledException.class)
    public ResponseEntity<ApiResponse<Void>> handleFlinkSqlDisabled(
            com.dataark.server.task.flinksql.FlinkSqlGate.DisabledException ex) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(ApiResponse.failure(ErrorCodes.FLINK_SQL_DISABLED, ex.getMessage(), traceId(), null));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Void>> handleValidation(MethodArgumentNotValidException ex) {
        Map<String, String> errors = new LinkedHashMap<>();
        for (FieldError fieldError : ex.getBindingResult().getFieldErrors()) {
            errors.putIfAbsent(fieldError.getField(), fieldError.getDefaultMessage());
        }
        return ResponseEntity.badRequest()
                .body(ApiResponse.failure(ErrorCodes.VALIDATION_FAILED, "请求参数校验失败", traceId(), errors));
    }

    @ExceptionHandler({ConstraintViolationException.class, HandlerMethodValidationException.class})
    public ResponseEntity<ApiResponse<Void>> handleConstraintViolation(Exception ex) {
        return ResponseEntity.badRequest()
                .body(ApiResponse.failure(ErrorCodes.VALIDATION_FAILED, "请求参数校验失败", traceId(), null));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    public ResponseEntity<ApiResponse<Void>> handleUnreadableRequest(Exception ex) {
        return ResponseEntity.badRequest()
                .body(ApiResponse.failure(ErrorCodes.BAD_REQUEST, "请求体格式不正确或字段类型不匹配", traceId(), null));
    }

    /**
     * 框架层的「客户端用法错误」：这类不是服务缺陷，不能落到兜底 500。
     *
     * <p>真实影响：用错 HTTP 方法或上传超过 multipart 上限时，用户原本会看到
     * 「服务内部错误，请凭 traceId 排查」并在日志里打 ERROR —— 既误导又制造日志噪音。
     */
    @ExceptionHandler(org.springframework.web.HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiResponse<Void>> handleMethodNotSupported(
            org.springframework.web.HttpRequestMethodNotSupportedException ex) {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .body(ApiResponse.failure(ErrorCodes.METHOD_NOT_ALLOWED,
                        "该接口不支持 " + ex.getMethod() + " 方法", traceId(), null));
    }

    @ExceptionHandler(org.springframework.web.HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ApiResponse<Void>> handleMediaTypeNotSupported(
            org.springframework.web.HttpMediaTypeNotSupportedException ex) {
        return ResponseEntity.status(HttpStatus.UNSUPPORTED_MEDIA_TYPE)
                .body(ApiResponse.failure(ErrorCodes.UNSUPPORTED_MEDIA_TYPE,
                        "不支持的 Content-Type，请使用 application/json 或 multipart/form-data",
                        traceId(), null));
    }

    @ExceptionHandler(org.springframework.web.bind.MissingServletRequestParameterException.class)
    public ResponseEntity<ApiResponse<Void>> handleMissingParameter(
            org.springframework.web.bind.MissingServletRequestParameterException ex) {
        return ResponseEntity.badRequest()
                .body(ApiResponse.failure(ErrorCodes.BAD_REQUEST,
                        "缺少必需的请求参数：" + ex.getParameterName(), traceId(), null));
    }

    /** 上传缺少 file 字段（Kettle 迁移等 multipart 接口）。 */
    @ExceptionHandler(org.springframework.web.multipart.support.MissingServletRequestPartException.class)
    public ResponseEntity<ApiResponse<Void>> handleMissingPart(
            org.springframework.web.multipart.support.MissingServletRequestPartException ex) {
        return ResponseEntity.badRequest()
                .body(ApiResponse.failure(ErrorCodes.BAD_REQUEST,
                        "缺少上传内容：表单字段 " + ex.getRequestPartName(), traceId(), null));
    }

    /**
     * 上传文件超过上限（spring.servlet.multipart.max-file-size）。
     *
     * <p>必须单独映射：否则用户上传一个 30MB 的 Kettle 包只会看到「服务内部错误」。
     */
    @ExceptionHandler(org.springframework.web.multipart.MaxUploadSizeExceededException.class)
    public ResponseEntity<ApiResponse<Void>> handleUploadTooLarge(
            org.springframework.web.multipart.MaxUploadSizeExceededException ex) {
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                .body(ApiResponse.failure(ErrorCodes.PAYLOAD_TOO_LARGE,
                        "上传文件超过大小上限（默认单文件 20MB / 请求 25MB），请拆分或压缩后重试",
                        traceId(), null));
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ApiResponse<Void>> handleNoResource(NoResourceFoundException ex) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(ApiResponse.failure(ErrorCodes.NOT_FOUND, "接口不存在", traceId(), null));
    }

    /**
     * 引擎（Flink CDC CLI / REST）调用失败：502 + 可读消息。
     *
     * <p>不能用 500：这是**上游依赖**不可用，不是本服务内部缺陷；消息已由引擎层脱敏。
     */
    @ExceptionHandler(com.dataark.engine.flink.EngineException.class)
    public ResponseEntity<ApiResponse<Void>> handleEngineException(
            com.dataark.engine.flink.EngineException exception) {
        String traceId = TraceIdFilter.currentTraceId();
        log.warn("引擎调用失败 traceId={} message={}", traceId, exception.getMessage());
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                .body(ApiResponse.failure(ErrorCodes.ENGINE_CALL_FAILED, exception.getMessage(), traceId, null));
    }

    /**
     * 唯一约束冲突（并发创建同名任务或同 server-id）。
     *
     * <p>B06 的唯一性由数据库唯一索引兜底：校验与插入之间仍有竞态窗口，
     * 这里把底层异常转成可读的 409，而不是 500。
     */
    @ExceptionHandler({org.springframework.dao.DataIntegrityViolationException.class,
            org.springframework.jdbc.UncategorizedSQLException.class})
    public ResponseEntity<ApiResponse<Void>> handleConstraintViolation(RuntimeException exception) {
        String traceId = TraceIdFilter.currentTraceId();
        if (isUniqueViolation(exception)) {
            log.warn("唯一约束冲突 traceId={} message={}", traceId, exception.getMessage());
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(ApiResponse.failure(ErrorCodes.CONFLICT,
                            "数据冲突：server-id 或任务名称已被占用（可能由并发操作触发），请刷新后重试",
                            traceId, null));
        }
        // 其它数据完整性问题：不是唯一冲突，按内部错误处理（不谎报成冲突）
        log.error("数据库约束错误 traceId={}", traceId, exception);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ApiResponse.failure(ErrorCodes.INTERNAL_ERROR, "数据写入失败，请凭 traceId 排查", traceId, null));
    }

    /**
     * 判断是否为唯一约束冲突。
     *
     * <p>SQLite（本项目元数据库）的冲突在 Spring 侧可能被翻译成
     * {@code UncategorizedSQLException}（SQL state 为 null），因此不能只靠异常类型，
     * 必须看消息里的 {@code UNIQUE constraint} / {@code DUPLICATE} / {@code 23505}。
     */
    static boolean isUniqueViolation(Throwable throwable) {
        Throwable current = throwable;
        while (current != null) {
            String message = current.getMessage();
            if (message != null) {
                String upper = message.toUpperCase(java.util.Locale.ROOT);
                if (upper.contains("UNIQUE CONSTRAINT") || upper.contains("DUPLICATE ENTRY")
                        || upper.contains("UNIQUE INDEX")) {
                    return true;
                }
            }
            current = current.getCause() == current ? null : current.getCause();
        }
        return false;
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleUnexpected(Exception ex) {
        log.error("未处理异常 traceId={}", traceId(), ex);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ApiResponse.failure(ErrorCodes.INTERNAL_ERROR, "服务内部错误，请凭 traceId 排查", traceId(), null));
    }

    private static String traceId() {
        return TraceIdFilter.currentTraceId();
    }
}
