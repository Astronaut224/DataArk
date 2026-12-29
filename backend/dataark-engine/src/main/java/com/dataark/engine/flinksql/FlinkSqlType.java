package com.dataark.engine.flinksql;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 首期 Flink SQL 类型映射与兼容性判断。
 *
 * <p>解析失败表示不在首期受限列类型内（如 datetime、float、boolean、unsigned）；
 * 解析成功但 {@link #inCapabilityList(FlinkSqlCapabilities)} 为 false 表示类型本身已建模、
 * 但尚未通过真机证据进入能力清单。BOOLEAN 只作为表达式内部谓词类型，不是可声明列类型。
 */
public record FlinkSqlType(Kind kind, int precision, int scale, int length) {

    public enum Kind {
        INT, BIGINT, DECIMAL, VARCHAR, BOOLEAN
    }

    private static final Pattern INT = Pattern.compile("^(?:int|integer)(?:\\(\\d+\\))?$");
    private static final Pattern BIGINT = Pattern.compile("^bigint(?:\\(\\d+\\))?$");
    /**
     * MySQL 报 decimal(p,s)；Doris 3.x 报 decimalv3(p, s)（旧版为 decimalv2）。
     * 三者对首期类型矩阵等价，渲染时统一输出 Flink 的 DECIMAL(p,s)，不把存储引擎别名带进 Flink DDL。
     */
    private static final Pattern DECIMAL =
            Pattern.compile("^decimal(?:v[23])?\\((\\d+),(\\d+)\\)$");
    private static final Pattern VARCHAR = Pattern.compile("^varchar\\((\\d+)\\)$");

    public static FlinkSqlType ofInt() {
        return new FlinkSqlType(Kind.INT, 10, 0, 0);
    }

    public static FlinkSqlType ofBigint() {
        return new FlinkSqlType(Kind.BIGINT, 19, 0, 0);
    }

    public static FlinkSqlType ofDecimal(int precision, int scale) {
        return new FlinkSqlType(Kind.DECIMAL, precision, scale, 0);
    }

    public static FlinkSqlType ofVarchar(int length) {
        return new FlinkSqlType(Kind.VARCHAR, 0, 0, length);
    }

    public static FlinkSqlType ofBoolean() {
        return new FlinkSqlType(Kind.BOOLEAN, 0, 0, 0);
    }

    /**
     * 解析 MySQL/Doris 元数据中的类型名；不在首期类型集合内时返回 {@code null}。
     */
    public static FlinkSqlType parse(String raw) {
        if (raw == null) {
            return null;
        }
        String text = raw.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
        if (text.isEmpty()) {
            return null;
        }
        if (INT.matcher(text).matches()) {
            return ofInt();
        }
        if (BIGINT.matcher(text).matches()) {
            return ofBigint();
        }
        Matcher decimal = DECIMAL.matcher(text);
        if (decimal.matches()) {
            int precision;
            int scale;
            try {
                precision = Integer.parseInt(decimal.group(1));
                scale = Integer.parseInt(decimal.group(2));
            } catch (NumberFormatException e) {
                return null;
            }
            if (precision < 1 || precision > 38 || scale < 0 || scale > precision) {
                return null;
            }
            return ofDecimal(precision, scale);
        }
        Matcher varchar = VARCHAR.matcher(text);
        if (varchar.matches()) {
            int length;
            try {
                length = Integer.parseInt(varchar.group(1));
            } catch (NumberFormatException e) {
                return null;
            }
            if (length < 1 || length > 65535) {
                return null;
            }
            return ofVarchar(length);
        }
        return null;
    }

    /** Flink SQL 类型文本。 */
    public String sqlType() {
        return switch (kind) {
            case INT -> "INT";
            case BIGINT -> "BIGINT";
            case DECIMAL -> "DECIMAL(" + precision + "," + scale + ")";
            case VARCHAR -> "VARCHAR(" + length + ")";
            case BOOLEAN -> "BOOLEAN";
        };
    }

    /** 是否已在服务端能力清单中声明。 */
    public boolean inCapabilityList(FlinkSqlCapabilities capabilities) {
        return switch (kind) {
            case INT -> capabilities.types().contains("INT");
            case BIGINT -> capabilities.types().contains("BIGINT");
            case DECIMAL -> capabilities.types().contains("DECIMAL(p,s)");
            case VARCHAR -> capabilities.types().contains("VARCHAR(n)");
            case BOOLEAN -> false;
        };
    }

    public boolean isNumeric() {
        return kind == Kind.INT || kind == Kind.BIGINT || kind == Kind.DECIMAL;
    }

    public boolean isString() {
        return kind == Kind.VARCHAR;
    }

    public boolean isBoolean() {
        return kind == Kind.BOOLEAN;
    }

    /**
     * 是否能按首期保守规则直接写入目标列（只允许等型或安全放大，不做隐式截断）。
     */
    public boolean canAssignTo(FlinkSqlType target) {
        if (target == null) {
            return false;
        }
        return switch (kind) {
            case INT -> target.kind == Kind.INT || target.kind == Kind.BIGINT;
            case BIGINT -> target.kind == Kind.BIGINT;
            case DECIMAL -> target.kind == Kind.DECIMAL
                    && precision <= target.precision
                    && scale <= target.scale
                    && (precision - scale) <= (target.precision - target.scale);
            case VARCHAR -> target.kind == Kind.VARCHAR && length <= target.length;
            case BOOLEAN -> target.kind == Kind.BOOLEAN;
        };
    }

    @Override
    public String toString() {
        return sqlType();
    }
}
