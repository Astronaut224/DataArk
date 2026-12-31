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
    /** 功能开关的 key 不存在（运维中心 → 功能开关，ADR-0066）。 */
    public static final String FEATURE_NOT_FOUND = "FEATURE_NOT_FOUND";
    /** ETL 能力未启用（服务端开关关闭）；不是用户配置错误。 */
    public static final String ETL_DISABLED = "ETL_DISABLED";
    /** Flink SQL 流式任务未启用（运行时功能开关关闭，或配置默认值 false）；不是用户配置错误。 */
    public static final String FLINK_SQL_DISABLED = "FLINK_SQL_DISABLED";
    /** Flink SQL 任务保存/更新时，目标 Doris 表已被其它任务占用。 */
    public static final String FLINK_SQL_TARGET_CONFLICT = "FLINK_SQL_TARGET_CONFLICT";
    /** Flink SQL 任务保存/更新时，两侧 server-id 区间与其它任务重叠。 */
    public static final String FLINK_SQL_SERVER_ID_CONFLICT = "FLINK_SQL_SERVER_ID_CONFLICT";
    /** 删除 Flink SQL 任务时存在活跃运行（R3-T03 起可触发）。 */
    public static final String FLINK_SQL_TASK_ACTIVE_RUN = "FLINK_SQL_TASK_ACTIVE_RUN";
    /** 启动 Flink SQL 运行前静态/L4 校验未通过。 */
    public static final String FLINK_SQL_VALIDATION_FAILED = "FLINK_SQL_VALIDATION_FAILED";
    /** 启动时 L4 离线编译依赖不可用（未验证，不得启动）。 */
    public static final String FLINK_SQL_L4_UNAVAILABLE = "FLINK_SQL_L4_UNAVAILABLE";
    /** 启动时元数据/校验输入不可用（未验证，不得启动）。 */
    public static final String FLINK_SQL_UNVERIFIED = "FLINK_SQL_UNVERIFIED";
    /** 启动时结构指纹与保存时不一致（结构漂移，需重新保存版本）。 */
    public static final String FLINK_SQL_STRUCTURE_CHANGED = "FLINK_SQL_STRUCTURE_CHANGED";
    /** Flink SQL 运行必须走专属集群，但专属集群能力未启用。 */
    public static final String FLINK_SQL_DEDICATED_DISABLED = "FLINK_SQL_DEDICATED_DISABLED";
    /** Flink SQL 启动前复核专属集群容量不足（不排队、不创建集群）。 */
    public static final String FLINK_SQL_DEDICATED_CAPACITY = "FLINK_SQL_DEDICATED_CAPACITY";
    /** SQL Client / Flink home / 连接器 jar 配置缺失，无法提交运行。 */
    public static final String FLINK_SQL_ENGINE_NOT_CONFIGURED = "FLINK_SQL_ENGINE_NOT_CONFIGURED";
    /** SQL Client 提交失败（运行记录保留 FAILED，专属集群与临时文件已清理）。 */
    public static final String FLINK_SQL_SUBMIT_FAILED = "FLINK_SQL_SUBMIT_FAILED";
    public static final String INTERNAL_ERROR = "INTERNAL_ERROR";

    /* ---------- 统一登录（SSO，docs/SSO-INTEGRATION-PLAN.md） ---------- */
    /** 功能未启用或配置不完整（缺验票地址/共享密钥）。 */
    public static final String SSO_DISABLED = "SSO_DISABLED";
    public static final String SSO_TICKET_MISSING = "SSO_TICKET_MISSING";
    /** 票据无效/过期/已消费。 */
    public static final String SSO_TICKET_INVALID = "SSO_TICKET_INVALID";
    /** 身份源不可达、超时或返回无法解析的数据。 */
    public static final String SSO_UPSTREAM_UNAVAILABLE = "SSO_UPSTREAM_UNAVAILABLE";
    /** 公开接口被刷时的明确拒绝（不做排队）。 */
    public static final String SSO_RATE_LIMITED = "SSO_RATE_LIMITED";
    public static final String SSO_USER_NOT_PROVISIONED = "SSO_USER_NOT_PROVISIONED";
    public static final String SSO_USER_DISABLED = "SSO_USER_DISABLED";
    /** 账号存在但**未放行**统一登录（白名单未勾）。这是防撞名冒名的关键一条。 */
    public static final String SSO_LOGIN_NOT_ALLOWED = "SSO_LOGIN_NOT_ALLOWED";
    public static final String SSO_USERNAME_INVALID = "SSO_USERNAME_INVALID";
    public static final String SSO_USERNAME_CONFLICT = "SSO_USERNAME_CONFLICT";

    /* ---------- 用户管理 ---------- */
    public static final String USER_NOT_FOUND = "USER_NOT_FOUND";
    /** 不能停用/降级最后一个可用管理员（否则没人能再管理系统）。 */
    public static final String LAST_ADMIN_PROTECTED = "LAST_ADMIN_PROTECTED";

    private ErrorCodes() {
    }
}
