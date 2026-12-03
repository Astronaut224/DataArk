package com.dataark.server.metadata;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 区间建议值：必须与补数/核对的「左闭右开」谓词一致，否则会漏掉最后一行。
 */
class BoundSuggestionsTest {

    @Test
    @DisplayName("数字：结束值 = max + 1（左闭右开，不能漏掉最大 id）")
    void numericEndIsExclusive() {
        String[] range = BoundSuggestions.numeric("1", "100");
        assertThat(range).containsExactly("1", "101");
    }

    @Test
    @DisplayName("数字：max 已是 Long.MAX 或非整数时不给建议（宁可不填，也不给错区间）")
    void numericInvalidOrOverflowReturnsNull() {
        assertThat(BoundSuggestions.numeric("1", String.valueOf(Long.MAX_VALUE))).isNull();
        assertThat(BoundSuggestions.numeric("1", "not-a-number")).isNull();
        assertThat(BoundSuggestions.numeric(null, "100")).isNull();
    }

    @Test
    @DisplayName("时间：结束值 = max + 1 秒，并统一成 ISO（T 分隔，与补数谓词一致）")
    void timeEndIsNextSecondInIso() {
        String[] range = BoundSuggestions.time("2026-01-01 00:00:00", "2026-12-03 10:00:00");
        assertThat(range).containsExactly("2026-01-01T00:00:00", "2026-12-03T10:00:01");
    }

    @Test
    @DisplayName("时间：兼容带小数秒与纯日期写法")
    void timeAcceptsFractionAndDateOnly() {
        String[] fraction = BoundSuggestions.time(
                "2026-01-01 00:00:00.123", "2026-12-03 10:00:00.999");
        assertThat(fraction).containsExactly("2026-01-01T00:00:00", "2026-12-03T10:00:01");

        String[] dateOnly = BoundSuggestions.time("2026-01-01", "2026-12-03");
        assertThat(dateOnly).containsExactly("2026-01-01T00:00:00", "2026-12-03T00:00:01");
    }

    @Test
    @DisplayName("列类型 → 区间类型：整型/小数算 NUMBER，date/datetime 算 TIME，其余 OTHER")
    void kindOfColumnType() {
        assertThat(JdbcMetadataReader.kindOf("bigint")).isEqualTo("NUMBER");
        assertThat(JdbcMetadataReader.kindOf("bigint unsigned")).isEqualTo("NUMBER");
        assertThat(JdbcMetadataReader.kindOf("decimal(12,2)")).isEqualTo("NUMBER");
        assertThat(JdbcMetadataReader.kindOf("datetime")).isEqualTo("TIME");
        assertThat(JdbcMetadataReader.kindOf("varchar(64)")).isEqualTo("OTHER");
    }
}
