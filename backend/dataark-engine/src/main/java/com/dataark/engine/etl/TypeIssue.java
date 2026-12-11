package com.dataark.engine.etl;

import java.util.Objects;

/**
 * 一条校验问题。
 *
 * <p>{@code code} 是**稳定编号**（测试与前端按它做分支，不解析文案），文案面向用户、
 * 必须给可执行的下一步。
 *
 * @param code    稳定问题码，见 {@link Issues}
 * @param message 面向用户的中文说明
 */
public record TypeIssue(String code, String message) {

    public TypeIssue {
        Objects.requireNonNull(code, "code");
        Objects.requireNonNull(message, "message");
    }

    @Override
    public String toString() {
        return code + " " + message;
    }

    /** 问题码常量。编号按"阶段 + 类别"分配，**只增不改**（已发布的码不能复用）。 */
    public static final class Issues {

        private Issues() {
        }

        /** 未知列（源表里没有这个列）。 */
        public static final String UNKNOWN_COLUMN = "E100";
        /** 函数不在白名单。 */
        public static final String FUNCTION_NOT_ALLOWED = "E101";
        /** 函数参数个数不对。 */
        public static final String ARITY_MISMATCH = "E102";
        /** 函数参数类型不对。 */
        public static final String ARGUMENT_TYPE = "E103";
        /** 算术操作数不是数值。 */
        public static final String ARITHMETIC_NOT_NUMERIC = "E110";
        /** 比较两侧类型不可比。 */
        public static final String COMPARISON_TYPE = "E111";
        /** 逻辑运算要求布尔。 */
        public static final String LOGICAL_NOT_BOOLEAN = "E112";
        /** 除法必须包在 ROUND 里（裸除法）。 */
        public static final String DIVISION_NOT_ROUNDED = "E120";
        /** 除数为字面量 0。 */
        public static final String DIVISION_BY_ZERO = "E121";
        /** 除数不是非零字面量（未确认风险）。 */
        public static final String DIVISION_DIVISOR_UNGUARDED = "E122";
        /** 该除法类型组合尚未经真实引擎验证。 */
        public static final String DIVISION_COMBINATION_UNVERIFIED = "E123";
        /** 可空列参与算术（CDC 不做 NULL 传播）。 */
        public static final String NULLABLE_ARITHMETIC = "E130";
        /** 可空列参与比较（CDC 可能抛 NPE，未验证）。 */
        public static final String NULLABLE_COMPARISON = "E131";
        /** 整数运算未提升，可能回绕。 */
        public static final String INTEGER_NOT_WIDENED = "E140";
        /** 用户显式 CAST 会丢失精度/长度。 */
        public static final String CAST_LOSES_PRECISION = "E150";
        /** 用户显式 CAST 类型不支持。 */
        public static final String CAST_TYPE_NOT_ALLOWED = "E151";
        /** CASE 分支结果类型不一致。 */
        public static final String CASE_TYPE_MISMATCH = "E160";
        /** CASE 没有 ELSE 且目标列不可空。 */
        public static final String CASE_MAY_BE_NULL = "E161";
        /** 结果类型放不进目标列。 */
        public static final String TARGET_CAPACITY = "E170";
        /** 目标列可空但表达式结果不可空（这是允许的，方向相反才需要检查）。 */
        public static final String TARGET_NOT_NULL = "E171";
        /** 字面量运算在编译期就溢出了。 */
        public static final String CONSTANT_OVERFLOW = "E180";
        /** 表达式语法错误。 */
        public static final String SYNTAX = "E190";
        /** L4：CDC 编译校验不可用（未配置/加载失败）。 */
        public static final String L4_UNAVAILABLE = "E200";
        /** L4：CDC 侧编译失败。 */
        public static final String L4_COMPILE_FAILED = "E201";
    }
}
