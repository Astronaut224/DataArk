package com.dataark.server.task.etl;

import com.dataark.engine.etl.EtlColumn;
import com.dataark.engine.etl.SqlType;
import com.dataark.server.metadata.ColumnInfo;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把 {@code information_schema} 的 {@code COLUMN_TYPE} 文本映射成引擎的 {@link SqlType}。
 *
 * <p>为什么需要这一层：表达式校验必须知道**列的类型与可空性**（可空列参与算术会被拒），
 * 而元数据侧给的是 MySQL 原文（如 {@code decimal(12,4)}、{@code int unsigned}）。
 *
 * <p>**未知类型一律报错，不猜**：猜成 DECIMAL 会让校验规则悄悄失效
 * （例如把 {@code text} 当成 STRING(255) 就可能放过长度溢出）。
 */
public final class SqlTypeMapper {

    /**
     * DECIMAL 的三种写法都要认：
     * <ul>
     *   <li>MySQL：{@code decimal(12,4)}（逗号后无空格）；</li>
     *   <li>Doris 3.x：{@code decimalv3(20, 6)}（**带 v3 后缀，且逗号后有空格**）。</li>
     * </ul>
     *
     * <p>2026-12-11 真机实测：只认 {@code decimal(...)} 时，Doris 目标表里的 DECIMAL 列会被判成
     * "不支持的类型"，随后校验器把它当成"目标列不存在"，报出
     * 「计算列 c_amount 在目标表里不存在（平台不会自动建列/改列）」——列明明在表里，
     * 这个文案会把排障方向带偏（以为要手工建列）。
     */
    private static final Pattern DECIMAL =
            Pattern.compile("(?:decimal|decimalv3|decimalv2)\\s*\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)");
    private static final Pattern VARCHAR = Pattern.compile("(?:var)?char\\((\\d+)\\)");
    private static final Pattern BINARY_LEN = Pattern.compile("(?:var)?binary\\((\\d+)\\)");

    private SqlTypeMapper() {
    }

    /** 映射失败：{@code message} 直接给用户看（说明哪一列、什么类型不支持）。 */
    public static final class UnsupportedTypeException extends RuntimeException {
        public UnsupportedTypeException(String message) {
            super(message);
        }
    }

    /** 单列 → {@link EtlColumn}。 */
    public static EtlColumn toEtlColumn(ColumnInfo column) {
        return new EtlColumn(column.name(), toSqlType(column.name(), column.dataType()), column.nullable());
    }

    /** 类型文本 → {@link SqlType}。 */
    public static SqlType toSqlType(String columnName, String dataType) {
        if (dataType == null || dataType.isBlank()) {
            throw new UnsupportedTypeException("列 `" + columnName + "` 没有类型信息，无法做表达式校验");
        }
        String type = dataType.trim().toLowerCase(Locale.ROOT);
        // 去掉 unsigned / zerofill 之类的修饰，只保留基类型与精度
        type = type.replace(" unsigned", "").replace(" zerofill", "").trim();

        if (type.equals("tinyint(1)") || type.equals("boolean") || type.equals("bool")) {
            // MySQL 的 tinyint(1) 常被当布尔用；本期白名单不开放布尔运算，按 INT 处理更安全
            return SqlType.intType();
        }
        if (type.startsWith("tinyint") || type.startsWith("smallint") || type.startsWith("mediumint")
                || type.startsWith("int") || type.startsWith("integer")) {
            return SqlType.intType();
        }
        if (type.startsWith("bigint")) {
            return SqlType.bigint();
        }
        Matcher decimal = DECIMAL.matcher(type);
        if (decimal.matches()) {
            int precision = Integer.parseInt(decimal.group(1));
            int scale = Integer.parseInt(decimal.group(2));
            if (precision > 38) {
                throw new UnsupportedTypeException("列 `" + columnName + "` 的 " + dataType
                        + " 精度超过 38 位，超出本期支持范围");
            }
            return SqlType.decimal(precision, scale);
        }
        if (type.equals("decimal") || type.startsWith("numeric")) {
            // 无精度的 DECIMAL 在 MySQL 里等价 DECIMAL(10,0)
            return SqlType.decimal(10, 0);
        }
        Matcher varchar = VARCHAR.matcher(type);
        if (varchar.matches()) {
            return SqlType.string(Integer.parseInt(varchar.group(1)));
        }
        Matcher binary = BINARY_LEN.matcher(type);
        if (binary.matches()) {
            return SqlType.string(Integer.parseInt(binary.group(1)));
        }
        if (type.startsWith("char(")) {
            return SqlType.string(1);
        }
        if (type.startsWith("text") || type.startsWith("longtext") || type.startsWith("mediumtext")
                || type.startsWith("tinytext")) {
            throw new UnsupportedTypeException("列 `" + columnName + "` 的 " + dataType
                    + " 长度不确定，本期不支持参与表达式（请改用 VARCHAR 列）");
        }
        if (type.startsWith("float") || type.startsWith("double") || type.startsWith("real")) {
            // 浮点参与表达式会引入二进制误差，与"禁止隐式精度损失"冲突，本期不开放
            throw new UnsupportedTypeException("列 `" + columnName + "` 是浮点类型 " + dataType
                    + "，本期表达式不支持浮点（请先 CAST 到 DECIMAL，或改用 DECIMAL 列）");
        }
        if (type.startsWith("date") || type.startsWith("time") || type.startsWith("year")) {
            throw new UnsupportedTypeException("列 `" + columnName + "` 是日期时间类型 " + dataType
                    + "，本期表达式不支持日期函数");
        }
        if (type.startsWith("json") || type.startsWith("blob") || type.startsWith("bit")) {
            throw new UnsupportedTypeException("列 `" + columnName + "` 的类型 " + dataType + " 本期不支持");
        }
        throw new UnsupportedTypeException("列 `" + columnName + "` 的类型 `" + dataType
                + "` 无法映射到受支持的类型集合（INT/BIGINT/DECIMAL/VARCHAR）");
    }
}
