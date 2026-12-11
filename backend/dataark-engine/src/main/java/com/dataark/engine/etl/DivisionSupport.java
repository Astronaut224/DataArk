package com.dataark.engine.etl;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 除法的"已验证参数组合"白名单。
 *
 * <p>背景（ETL-PLAN §6.13）：CDC 的除法结果 scale 与 MySQL 不一致——
 * {@code DECIMAL(30,10)/DECIMAL(30,10)} 得到 scale 0（{@code 10/3 → 3.0}），
 * {@code DECIMAL(12,4)/DECIMAL(12,4)} 得到 scale 4（{@code 2.5/3 → 0.8333}），
 * 而 MySQL 按 {@code div_precision_increment} 给出 8 位。**外层 ROUND 也不能普遍恢复中间丢掉的精度**。
 *
 * <p>所以除法不是"规则正确就能开"，而是**只能在实测确认两侧逐格一致的组合上开放**：
 * 组合 = （操作数统一后的类型 precision/scale，ROUND 的小数位）。表里没有的组合一律拒绝（{@code E123}）。
 *
 * <p>维护要求：每次新增组合，必须同时把真实引擎对照结果记进
 * {@code docs/ETL-PLAN.md} §6.13 与 {@code tests/etl-numeric-semantics}，**不允许凭推断加条目**。
 */
public final class DivisionSupport {

    /**
     * 一个已验证组合。
     *
     * @param precision  操作数统一后的 DECIMAL precision
     * @param scale      操作数统一后的 DECIMAL scale
     * @param roundScale ROUND(x, n) 里的 n
     */
    public record Combo(int precision, int scale, int roundScale) {

        @Override
        public String toString() {
            return "DECIMAL(" + precision + "," + scale + ")+ROUND(_, " + roundScale + ")";
        }
    }

    /**
     * 已验证组合（来源：P0 的 70 格矩阵 + P1 的除法专项矩阵，均为真实引擎逐格对照）。
     *
     * <p>2026-12-10 P0 矩阵：`ROUND(d1 / d2, 2)`（源列 DECIMAL(12,4)）在全部行与 MySQL 一致。
     */
    private static final Set<Combo> VERIFIED = new LinkedHashSet<>(Set.of(
            new Combo(12, 4, 2)));

    private DivisionSupport() {
    }

    /** 该操作数类型 + ROUND 小数位是否经过验证。 */
    public static boolean isVerified(SqlType operandType, int roundScale) {
        if (!operandType.isDecimal()) {
            // 整数除法：CDC 走整数除法、MySQL 返回小数，语义不同，从未验证，直接不放行
            return false;
        }
        return VERIFIED.contains(new Combo(operandType.precision(), operandType.scale(), roundScale));
    }

    /** 给用户看的"已验证组合"说明。 */
    public static String describe() {
        if (VERIFIED.isEmpty()) {
            return "（暂无）";
        }
        return VERIFIED.stream().map(Combo::toString).reduce((a, b) -> a + "、" + b).orElse("");
    }

    /** 供测试断言"注册表没有被偷偷扩大"。 */
    public static Set<Combo> verifiedCombos() {
        return Set.copyOf(VERIFIED);
    }
}
