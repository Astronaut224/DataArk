package com.dataark.server.query;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 值转换单测（ADR-0042 §5）。
 *
 * <p>这组用例针对的是"看起来对、其实是错的"展示：大数精度、时间偏移、二进制乱码、NULL 与空串混淆。
 * 这些错误在界面上看不出来，但会让用户拿着错数据做决定。
 */
class JdbcValueConverterTest {

    @Test
    @DisplayName("BIGINT 超过 2^53-1 转字符串，安全范围内保持数字")
    void convertsBigIntegersSafely() {
        assertThat(JdbcValueConverter.convert(42L, 100).value()).isEqualTo(42L);
        // JS Number.MAX_SAFE_INTEGER + 1：雪花 ID 量级
        JdbcValueConverter.Cell big = JdbcValueConverter.convert(9_007_199_254_740_992L, 100);
        assertThat(big.value()).isEqualTo("9007199254740992");
        assertThat(big.value()).isInstanceOf(String.class);
    }

    @Test
    @DisplayName("DECIMAL 一律字符串：金额不丢精度")
    void convertsDecimalAsString() {
        assertThat(JdbcValueConverter.convert(new BigDecimal("12345678901234.5678"), 100).value())
                .isEqualTo("12345678901234.5678");
        assertThat(JdbcValueConverter.convert(new BigDecimal("10.00"), 100).value()).isEqualTo("10.00");
    }

    @Test
    @DisplayName("NULL 与空串可区分")
    void distinguishesNullFromEmptyString() {
        assertThat(JdbcValueConverter.convert(null, 100).value()).isNull();
        assertThat(JdbcValueConverter.convert("", 100).value()).isEqualTo("");
    }

    @Test
    @DisplayName("时间不做二次换算：按驱动给出的墙上时间输出")
    void formatsTimestampWithoutTimezoneShift() {
        Timestamp timestamp = Timestamp.valueOf(LocalDateTime.of(2026, 11, 29, 8, 2, 17));
        assertThat(JdbcValueConverter.convert(timestamp, 100).value()).isEqualTo("2026-11-29 08:02:17");
    }

    @Test
    @DisplayName("二进制转十六进制预览并标记截断")
    void previewsBinary() {
        byte[] bytes = new byte[100];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) i;
        }
        JdbcValueConverter.Cell cell = JdbcValueConverter.convert(bytes, 100);
        assertThat((String) cell.value()).startsWith("0x000102").contains("100 字节");
        assertThat(cell.truncated()).isTrue();
    }

    @Test
    @DisplayName("超长文本按上限截断并标记")
    void truncatesLongText() {
        JdbcValueConverter.Cell cell = JdbcValueConverter.convert("x".repeat(50), 20);
        assertThat((String) cell.value()).startsWith("x".repeat(20)).contains("已截断");
        assertThat(cell.truncated()).isTrue();

        assertThat(JdbcValueConverter.convert("short", 20).truncated()).isFalse();
    }

    @Test
    @DisplayName("NaN/Infinity 转字符串：它们不是合法 JSON")
    void convertsNonFiniteDoubles() {
        assertThat(JdbcValueConverter.convert(Double.NaN, 100).value()).isEqualTo("NaN");
        assertThat(JdbcValueConverter.convert(Double.POSITIVE_INFINITY, 100).value()).isEqualTo("Infinity");
        assertThat(JdbcValueConverter.convert(1.5d, 100).value()).isEqualTo(1.5d);
    }

    @Test
    @DisplayName("BigInteger 小值转数字、大值转字符串")
    void convertsBigInteger() {
        assertThat(JdbcValueConverter.convert(BigInteger.valueOf(7), 100).value()).isEqualTo(7L);
        assertThat(JdbcValueConverter.convert(new BigInteger("123456789012345678901234567890"), 100).value())
                .isEqualTo("123456789012345678901234567890");
    }
}
