package com.dataark.server.metadata;

/**
 * 标识符校验与转义。
 *
 * <p>表名会出现在 information_schema 参数查询与 {@code SHOW CREATE TABLE} 语句中，
 * 后者无法使用占位符，因此必须先做严格白名单校验，再用反引号包裹。
 */
public final class SqlIdentifiers {

    private static final String IDENTIFIER_PATTERN = "[A-Za-z0-9_$]{1,64}";
    private static final String QUALIFIED_PATTERN = IDENTIFIER_PATTERN + "\\." + IDENTIFIER_PATTERN;

    private SqlIdentifiers() {
    }

    public static String requireIdentifier(String value, String label) {
        if (value == null || !value.matches(IDENTIFIER_PATTERN)) {
            throw new IllegalArgumentException(label + " 只允许字母、数字、下划线、$，长度 1-64");
        }
        return value;
    }

    /**
     * 校验 {@code db.table} 形式（同步任务里的表映射）。
     *
     * <p>与 {@link #requireIdentifier} 分开：元数据接口只需要裸表名（库由数据源配置决定），
     * 任务配置则需要显式库名，二者混用会导致「源表 只允许字母…」这类误报。
     */
    public static String requireQualifiedTable(String value, String label) {
        if (value == null || !value.matches(QUALIFIED_PATTERN)) {
            throw new IllegalArgumentException(
                    label + " 必须是 db.table 形式（库名与表名各允许字母、数字、下划线、$，长度 1-64）");
        }
        return value;
    }

    /** 反引号包裹；调用前必须已通过 {@link #requireIdentifier}。 */
    public static String quote(String identifier) {
        return "`" + identifier + "`";
    }
}
