package com.dataark.engine.flinksql;

/** 首期 Flink SQL 的稳定问题码。 */
public final class FlinkSqlProblemCodes {

    public static final String SQL_EMPTY = "F100";
    public static final String SQL_TOO_LONG = "F101";
    public static final String SQL_COMMENT = "F102";
    public static final String MULTI_STATEMENT = "F103";
    public static final String STAR_NOT_ALLOWED = "F108";
    public static final String SQL_SYNTAX = "F110";
    public static final String UNSUPPORTED_STATEMENT = "F111";
    public static final String UNSUPPORTED_CLAUSE = "F112";
    public static final String UNSUPPORTED_EXPRESSION = "F113";
    public static final String WHERE_UNSUPPORTED = "F114";
    /** 函数调用不在服务端能力清单内（首期函数白名单为空）。 */
    public static final String FUNCTION_NOT_ALLOWED = "F115";
    /** CAST 目标类型不是首期四种列类型。 */
    public static final String CAST_TYPE_UNSUPPORTED = "F116";
    /** 数值/字符串字面量超出首期类型范围。 */
    public static final String LITERAL_OUT_OF_RANGE = "F117";
    /** DECIMAL 运算结果超过 38 位精度。 */
    public static final String EXPRESSION_TYPE_OVERFLOW = "F118";
    /** 要求布尔表达式的位置得到了非布尔结果（WHERE/CASE WHEN/AND/OR/NOT）。 */
    public static final String BOOLEAN_EXPRESSION_REQUIRED = "F119";
    public static final String TABLE_MISMATCH = "F120";
    public static final String ALIAS_REQUIRED = "F121";
    public static final String ALIAS_CONFLICT = "F122";
    public static final String UNKNOWN_ALIAS = "F123";
    public static final String BARE_COLUMN = "F124";
    public static final String UNKNOWN_COLUMN = "F125";
    public static final String DUPLICATE_TARGET = "F126";
    /** 非裸列表达式投影必须显式使用 AS 指定目标列名。 */
    public static final String EXPRESSION_ALIAS_REQUIRED = "F127";
    public static final String JOIN_TYPE_UNSUPPORTED = "F130";
    public static final String JOIN_CONDITION_UNSUPPORTED = "F131";
    public static final String RIGHT_KEY_NOT_UNIQUE = "F132";
    public static final String PRIMARY_KEY_MISSING = "F133";
    public static final String TARGET_KEY_NOT_FROM_LEFT_PK = "F134";
    public static final String TARGET_NOT_UNIQUE_KEY = "F136";
    public static final String TARGET_COLUMN_MISSING = "F140";
    public static final String OUTPUT_NOT_IN_TARGET = "F141";
    public static final String SOURCE_TYPE_UNSUPPORTED = "F150";
    public static final String TYPE_NOT_AVAILABLE = "F151";
    public static final String TYPE_INCOMPATIBLE = "F152";
    public static final String TARGET_TYPE_UNSUPPORTED = "F153";
    public static final String METADATA_UNAVAILABLE = "F160";
    public static final String SOURCE_DATASOURCE_UNSUPPORTED = "F161";
    public static final String SINK_DATASOURCE_UNSUPPORTED = "F162";
    public static final String L4_UNAVAILABLE = "F170";
    public static final String L4_COMPILE_FAILED = "F171";
    public static final String RENDER_FAILED = "F172";
    /** 已保存版本的结构指纹与当前元数据不一致（结构漂移）。 */
    public static final String STRUCTURE_CHANGED = "F180";

    private FlinkSqlProblemCodes() {
    }
}
