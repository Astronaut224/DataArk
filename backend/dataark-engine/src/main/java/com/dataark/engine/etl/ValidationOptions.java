package com.dataark.engine.etl;

/**
 * 校验时允许的"风险确认"开关。
 *
 * <p>默认 {@link #strict()} 全关——所有未验证的组合一律拒绝。开关只能由**用户显式确认**后打开
 * （P5 的界面确认流程负责），并且打开本身要记审计。**不允许**在代码里为了"跑通"而默认放开。
 *
 * @param allowNullableArithmetic 允许可空列参与算术。CDC 的算术函数不做 NULL 传播
 *                                （实测 {@code NULL + 2} 抛 NPE 打死作业），打开等于接受运行期失败风险
 * @param allowNullableComparison 允许可空列参与比较。CDC 的比较函数在 NULL 上的行为**尚未验证**，
 *                                未验证前默认拒绝；P1 的真实引擎验证会给出结论
 * @param allowNonLiteralDivisor  允许除数不是非零字面量（例如列）。分母可能为 0 时会抛
 *                                {@code ArithmeticException} 打死作业（实测）
 * @param allowNarrowingCast      允许用户显式 CAST 到更窄的类型（可能截断/丢精度）
 */
public record ValidationOptions(boolean allowNullableArithmetic,
                                boolean allowNullableComparison,
                                boolean allowNonLiteralDivisor,
                                boolean allowNarrowingCast) {

    /** 默认：全部按"未验证即拒绝"处理。 */
    public static ValidationOptions strict() {
        return new ValidationOptions(false, false, false, false);
    }

    public ValidationOptions withAllowNullableArithmetic(boolean value) {
        return new ValidationOptions(value, allowNullableComparison, allowNonLiteralDivisor, allowNarrowingCast);
    }

    public ValidationOptions withAllowNullableComparison(boolean value) {
        return new ValidationOptions(allowNullableArithmetic, value, allowNonLiteralDivisor, allowNarrowingCast);
    }

    public ValidationOptions withAllowNonLiteralDivisor(boolean value) {
        return new ValidationOptions(allowNullableArithmetic, allowNullableComparison, value, allowNarrowingCast);
    }

    public ValidationOptions withAllowNarrowingCast(boolean value) {
        return new ValidationOptions(allowNullableArithmetic, allowNullableComparison, allowNonLiteralDivisor, value);
    }
}
