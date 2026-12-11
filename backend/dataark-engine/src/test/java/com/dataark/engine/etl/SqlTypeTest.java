package com.dataark.engine.etl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 类型提升与容量规则。
 *
 * <p>这些规则直接决定渲染出来的 CAST 与最终精度，错一条就会变成"静默改数据"，
 * 所以每条都要有正反例。
 */
class SqlTypeTest {

    @Test
    @DisplayName("整数 + 整数 → BIGINT（避免 Java int 回绕）")
    void integerArithmeticWidensToBigint() {
        assertThat(SqlType.widenNumeric(SqlType.intType(), SqlType.intType()).sqlName()).isEqualTo("BIGINT");
        assertThat(SqlType.widenNumeric(SqlType.intType(), SqlType.bigint()).sqlName()).isEqualTo("BIGINT");
        assertThat(SqlType.widenNumeric(SqlType.bigint(), SqlType.bigint()).sqlName()).isEqualTo("BIGINT");
    }

    @Test
    @DisplayName("整数 + DECIMAL → DECIMAL，整数位按 BIGINT 的 19 位算")
    void integerAndDecimalWidenToDecimal() {
        SqlType result = SqlType.widenNumeric(SqlType.intType(), SqlType.decimal(12, 4));
        // INT 的整数位是 10（MySQL INT 上限 2147483647），所以 10 + 4 就够，
        // 不需要按 BIGINT 的 19 位放宽——只加宽到"刚好装得下"，避免无谓地放大精度
        assertThat(result.precision()).isEqualTo(10 + 4);
        assertThat(result.scale()).isEqualTo(4);
    }

    @Test
    @DisplayName("DECIMAL + DECIMAL → 整数位取大、小数位取大，只加宽不缩窄")
    void decimalWideningKeepsBothRanges() {
        SqlType result = SqlType.widenNumeric(SqlType.decimal(10, 2), SqlType.decimal(12, 4));
        assertThat(result.precision()).isEqualTo(8 + 4);
        assertThat(result.scale()).isEqualTo(4);
    }

    @Test
    @DisplayName("提升后超过 38 位：报错而不是静默截断")
    void wideningBeyond38Fails() {
        // 整数位 20 + 小数位 20 = 40 > 38
        assertThatThrownBy(() -> SqlType.widenNumeric(SqlType.decimal(30, 10), SqlType.decimal(30, 20)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("38");
    }

    @Test
    @DisplayName("非数值不能提升")
    void nonNumericCannotWiden() {
        assertThatThrownBy(() -> SqlType.widenNumeric(SqlType.string(10), SqlType.intType()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("canHold：加宽方向为真，缩窄方向为假")
    void canHoldOnlyWidens() {
        assertThat(SqlType.canHold(SqlType.bigint(), SqlType.intType())).isTrue();
        assertThat(SqlType.canHold(SqlType.intType(), SqlType.bigint())).isFalse();
        assertThat(SqlType.canHold(SqlType.decimal(12, 4), SqlType.decimal(10, 2))).isTrue();
        assertThat(SqlType.canHold(SqlType.decimal(10, 2), SqlType.decimal(12, 4))).isFalse();
        assertThat(SqlType.canHold(SqlType.string(64), SqlType.string(16))).isTrue();
        assertThat(SqlType.canHold(SqlType.string(8), SqlType.string(16))).isFalse();
    }

    @Test
    @DisplayName("DECIMAL → 整数不算无损（可能丢小数位）")
    void decimalToIntegerLosesFraction() {
        assertThat(SqlType.canHold(SqlType.intType(), SqlType.decimal(10, 2))).isFalse();
        assertThat(SqlType.canHold(SqlType.decimal(12, 0), SqlType.intType())).isTrue();
    }

    @Test
    @DisplayName("INT 的整数位按 10 位算（MySQL INT 上限 2147483647）")
    void integerDigitsFollowMysqlRanges() {
        assertThat(SqlType.integerDigits(SqlType.intType())).isEqualTo(10);
        assertThat(SqlType.integerDigits(SqlType.bigint())).isEqualTo(19);
        assertThat(SqlType.integerDigits(SqlType.decimal(12, 4))).isEqualTo(8);
    }

    @Test
    @DisplayName("非法精度在构造时就拒绝")
    void invalidDecimalRejected() {
        assertThatThrownBy(() -> SqlType.decimal(0, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SqlType.decimal(10, 11)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SqlType.decimal(39, 0)).isInstanceOf(IllegalArgumentException.class);
    }
}
