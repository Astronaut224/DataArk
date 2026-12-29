package com.dataark.engine.flinksql;

/**
 * 一条结构化问题：稳定问题码 + 字段 + 原因 + 可执行建议。
 *
 * <p>字段可以是目标列、源列、表、连接条件、WHERE，或 SQL 子句名；
 * {@code position} 是 SQL 字符偏移（从 0 开始），没有可靠位置时为 {@code null}。
 */
public record FlinkSqlProblem(
        String code,
        String field,
        String message,
        String suggestion,
        Integer position) {

    public FlinkSqlProblem(String code, String field, String message, String suggestion) {
        this(code, field, message, suggestion, null);
    }

    /** 审计/日志用的简短描述，不含 SQL 原文。 */
    public String toMessage() {
        return field == null || field.isBlank()
                ? "[" + code + "] " + message
                : "[" + code + "] " + field + "：" + message;
    }
}
