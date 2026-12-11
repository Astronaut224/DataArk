package com.dataark.engine.etl;

import java.util.List;
import java.util.Objects;

/**
 * ETL 表达式的结果类型（受限集合）。
 *
 * <p>只保留 Flink CDC Pipeline Transform 与 MySQL 都能表达、且语义可对照的类型；
 * 刻意不引入 {@code VARIANT/ARRAY/MAP} 等复杂类型（白名单里禁止，见 ETL-PLAN §6.13）。
 *
 * <p>{@link Kind#STRING} 的 {@code precision} 表示**字符长度上限**；{@link Kind#DECIMAL} 用
 * {@code precision/scale} 表示十进制精度与小数位；整数类型忽略这两个字段。
 *
 * @param kind      类型种类
 * @param precision 精度（DECIMAL）/ 长度（STRING）；其它类型为 0
 * @param scale     小数位数（DECIMAL）；其它类型为 0
 */
public record SqlType(Kind kind, int precision, int scale) {

    /** 受限类型集合。 */
    public enum Kind {
        INT,
        BIGINT,
        DECIMAL,
        STRING,
        BOOLEAN
    }

    public SqlType {
        Objects.requireNonNull(kind, "kind");
        switch (kind) {
            case DECIMAL -> {
                if (precision < 1 || precision > 38 || scale < 0 || scale > precision) {
                    throw new IllegalArgumentException("DECIMAL 精度非法：" + precision + "," + scale);
                }
            }
            case STRING -> {
                // STRING 用 precision 表示**字符长度上限**（容量校验要用），scale 必须为 0
                if (precision < 1 || scale != 0) {
                    throw new IllegalArgumentException("STRING 需要正整数长度且 scale 为 0：" + precision + "," + scale);
                }
            }
            default -> {
                if (precision != 0 || scale != 0) {
                    // INT/BIGINT/BOOLEAN 不带精度；带值说明调用方搞错了，早暴露比静默忽略好
                    throw new IllegalArgumentException(kind + " 不支持 precision/scale");
                }
            }
        }
    }

    public static SqlType intType() {
        return new SqlType(Kind.INT, 0, 0);
    }

    public static SqlType bigint() {
        return new SqlType(Kind.BIGINT, 0, 0);
    }

    public static SqlType decimal(int precision, int scale) {
        return new SqlType(Kind.DECIMAL, precision, scale);
    }

    public static SqlType string(int length) {
        return new SqlType(Kind.STRING, length, 0);
    }

    public static SqlType bool() {
        return new SqlType(Kind.BOOLEAN, 0, 0);
    }

    public boolean isNumeric() {
        return kind == Kind.INT || kind == Kind.BIGINT || kind == Kind.DECIMAL;
    }

    public boolean isInteger() {
        return kind == Kind.INT || kind == Kind.BIGINT;
    }

    public boolean isDecimal() {
        return kind == Kind.DECIMAL;
    }

    public boolean isString() {
        return kind == Kind.STRING;
    }

    /** 渲染成两侧都认的类型名：{@code BIGINT} / {@code DECIMAL(10,2)} / {@code VARCHAR(64)}。 */
    public String sqlName() {
        return switch (kind) {
            case INT -> "INT";
            case BIGINT -> "BIGINT";
            case DECIMAL -> "DECIMAL(" + precision + "," + scale + ")";
            case STRING -> "VARCHAR(" + precision + ")";
            case BOOLEAN -> "BOOLEAN";
        };
    }

    /**
     * 数值提升：找到能同时容纳两个数值类型的**最小安全**类型。
     *
     * <p>规则（与 ETL-PLAN §6.13.2 一致，且只做**加宽**）：
     * <ul>
     *   <li>整数与整数 → {@code BIGINT}：CDC 的 {@code plus(int,int)} 会按 Java int 回绕
     *       （实测 {@code 2000000000*2 = -294967296}），所以整数运算一律提升到 BIGINT；</li>
     *   <li>整数与 DECIMAL → DECIMAL，整数位取 19（BIGINT 上限），小数位取 DECIMAL 的 scale；</li>
     *   <li>DECIMAL 与 DECIMAL → 精度取整数位最大值 + 小数位最大值，上限 38；</li>
     *   <li>绝不缩小：任何一方放不进去就报错，而不是静默截断。</li>
     * </ul>
     */
    public static SqlType widenNumeric(SqlType left, SqlType right) {
        if (!left.isNumeric() || !right.isNumeric()) {
            throw new IllegalArgumentException("只有数值类型可以提升：" + left.sqlName() + " / " + right.sqlName());
        }
        if (left.isInteger() && right.isInteger()) {
            return bigint();
        }
        int leftIntegerDigits = integerDigits(left);
        int rightIntegerDigits = integerDigits(right);
        int scale = Math.max(left.scale(), right.scale());
        int integerDigits = Math.max(leftIntegerDigits, rightIntegerDigits);
        int precision = Math.min(38, integerDigits + scale);
        if (integerDigits + scale > 38) {
            throw new IllegalArgumentException(
                    "数值提升后超出 DECIMAL 上限 38 位：" + left.sqlName() + " 与 " + right.sqlName());
        }
        return decimal(precision, scale);
    }

    /** 整数部分位数：INT 取 10、BIGINT 取 19、DECIMAL 取 precision - scale。 */
    public static int integerDigits(SqlType type) {
        return switch (type.kind()) {
            case INT -> 10;
            case BIGINT -> 19;
            case DECIMAL -> type.precision() - type.scale();
            default -> throw new IllegalArgumentException("非数值类型没有整数位：" + type.sqlName());
        };
    }

    /** 该类型能否**无损**容纳另一类型的值（用于目标列容量校验与自动 CAST 的合法性）。 */
    public static boolean canHold(SqlType target, SqlType value) {
        if (target.equals(value)) {
            return true;
        }
        if (target.isString() || value.isString()) {
            // 字符串只按长度判断；字符集/排序规则差异不在类型层处理（见白名单的边界矩阵）
            return target.isString() && value.isString() && target.precision() >= value.precision();
        }
        if (target.isInteger() && value.isInteger()) {
            return target.kind() == Kind.BIGINT || value.kind() == Kind.INT;
        }
        if (target.isInteger()) {
            // DECIMAL → 整数一定可能丢小数位，不算无损
            return false;
        }
        if (target.isDecimal() && value.isInteger()) {
            // 整数放进带小数位的 DECIMAL 是无损的：小数位空着，只要整数位够
            return (target.precision() - target.scale()) >= integerDigits(value);
        }
        if (target.isDecimal() && value.isDecimal()) {
            return target.scale() >= value.scale()
                    && (target.precision() - target.scale()) >= (value.precision() - value.scale());
        }
        return false;
    }

    /**
     * 描述两侧类型是否能直接比较（比较运算要求同型，否则由调用方插 CAST）。
     */
    public static boolean comparable(SqlType left, SqlType right) {
        if (left.equals(right)) {
            return true;
        }
        if (left.isNumeric() && right.isNumeric()) {
            return true;
        }
        return left.isString() && right.isString();
    }

    /** 便于测试与日志的稳定字符串。 */
    @Override
    public String toString() {
        return sqlName();
    }

    /** 一组类型里最宽的数值类型（用于 CASE 分支求公共类型）。 */
    public static SqlType commonNumeric(List<SqlType> types) {
        if (types == null || types.isEmpty()) {
            throw new IllegalArgumentException("types 不能为空");
        }
        SqlType result = types.get(0);
        for (int i = 1; i < types.size(); i++) {
            result = widenNumeric(result, types.get(i));
        }
        return result;
    }
}
