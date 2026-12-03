package com.dataark.server.reconcile;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 值规范化测试（核对正确性的地基）。
 *
 * <p>目标：**不制造假差异**（false positive 会让核对失去可信度），同时不吞掉真差异。
 */
class ValueNormalizerTest {

    @Test
    @DisplayName("NULL 与空串是不同值（真实差异，不能归一）")
    void nullDiffersFromEmptyString() {
        assertThat(ValueNormalizer.normalize(null)).isNull();
        assertThat(ValueNormalizer.normalize("")).isEmpty();
        assertThat(ValueNormalizer.normalize(null)).isNotEqualTo(ValueNormalizer.normalize(""));
    }

    @Test
    @DisplayName("数值：1.50 与 1.5 归一相等；1 与 1.0 也相等")
    void normalizesDecimalScale() {
        assertThat(ValueNormalizer.normalize(new BigDecimal("1.50")))
                .isEqualTo(ValueNormalizer.normalize(new BigDecimal("1.5")));
        assertThat(ValueNormalizer.normalize(new BigDecimal("1")))
                .isEqualTo(ValueNormalizer.normalize(new BigDecimal("1.0")));
        assertThat(ValueNormalizer.normalize(new BigDecimal("1000")))
                .isEqualTo(ValueNormalizer.normalize(new BigDecimal("1E+3")));
    }

    @Test
    @DisplayName("整数类型与数值字符串归一相同（MySQL 给 Long、Doris 可能给字符串）")
    void normalizesIntegerRepresentations() {
        assertThat(ValueNormalizer.normalize(123)).isEqualTo("123");
        assertThat(ValueNormalizer.normalize(123L)).isEqualTo("123");
        assertThat(ValueNormalizer.normalize(new BigDecimal("123"))).isEqualTo("123");
    }

    @Test
    @DisplayName("布尔：true/false 归一（不把 1 当布尔，避免与整数混淆）")
    void normalizesBoolean() {
        assertThat(ValueNormalizer.normalize(Boolean.TRUE)).isEqualTo("true");
        assertThat(ValueNormalizer.normalize(Boolean.FALSE)).isEqualTo("false");
        // 整型 1 保持 "1"，不会被误当成 true
        assertThat(ValueNormalizer.normalize(1)).isEqualTo("1");
    }

    @Test
    @DisplayName("时间：Timestamp 与 LocalDateTime 归一为同一文本；有毫秒才带毫秒")
    void normalizesTimestamps() {
        LocalDateTime dateTime = LocalDateTime.of(2026, 11, 24, 10, 30, 0);
        Timestamp timestamp = Timestamp.valueOf(dateTime);

        assertThat(ValueNormalizer.normalize(timestamp))
                .isEqualTo(ValueNormalizer.normalize(dateTime))
                .isEqualTo("2026-11-24 10:30:00");

        LocalDateTime withMillis = dateTime.withNano(123_000_000);
        assertThat(ValueNormalizer.normalize(withMillis)).isEqualTo("2026-11-24 10:30:00.123");
    }

    @Test
    @DisplayName("日期与二进制：LocalDate 用 ISO；byte[] 转 Base64（可存库、可比对）")
    void normalizesDateAndBinary() {
        assertThat(ValueNormalizer.normalize(LocalDate.of(2026, 11, 24))).isEqualTo("2026-11-24");
        byte[] bytes = new byte[] {1, 2, 3};
        assertThat(ValueNormalizer.normalize(bytes)).isEqualTo(ValueNormalizer.normalize(Arrays.copyOf(bytes, 3)));
    }

    @Test
    @DisplayName("行哈希：同值同哈希，不同值不同哈希；NULL 与空串哈希不同")
    void hashesRows() {
        String hashA = ValueNormalizer.hashOf(Arrays.asList("1", "abc", null));
        String hashB = ValueNormalizer.hashOf(Arrays.asList("1", "abc", null));
        String hashC = ValueNormalizer.hashOf(Arrays.asList("1", "abc", ""));
        String hashD = ValueNormalizer.hashOf(Arrays.asList("1", "abd", null));

        assertThat(hashA).isEqualTo(hashB);
        assertThat(hashA).isNotEqualTo(hashC);
        assertThat(hashA).isNotEqualTo(hashD);
    }

    @Test
    @DisplayName("行哈希：分隔符不会让 ['ab','c'] 与 ['a','bc'] 碰撞")
    void hashAvoidsSeparatorCollision() {
        assertThat(ValueNormalizer.hashOf(List.of("ab", "c")))
                .isNotEqualTo(ValueNormalizer.hashOf(List.of("a", "bc")));
    }

    @Test
    @DisplayName("Instant 与系统时区的 LocalDateTime 归一一致")
    void normalizesInstant() {
        Instant instant = Instant.parse("2026-11-24T02:30:00Z");
        LocalDateTime expected = LocalDateTime.ofInstant(instant, java.time.ZoneId.systemDefault());

        assertThat(ValueNormalizer.normalize(instant))
                .isEqualTo(ValueNormalizer.normalize(expected));
    }
}
