package com.dataark.server.datasource;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 源库时区探测的纯函数部分。
 *
 * <p>真实探测需要连库，放在集成环境；这里锁定最容易出错的**偏移格式化**：
 * 现场事故的直接原因就是“源库 +08:00，平台却发 UTC”，所以必须保证
 * 28800 秒一定被翻译成 Debezium 能识别、且语义无歧义的字符串。
 */
class SourceTimeZonesTest {

    @Test
    @DisplayName("偏移 0 → UTC（与历史行为兼容）")
    void zeroOffsetIsUtc() {
        assertThat(SourceTimeZones.formatOffset(0)).isEqualTo("UTC");
    }

    @Test
    @DisplayName("+08:00（28800 秒）→ GMT+08:00：现场真实事故值")
    void formatsChinaOffset() {
        assertThat(SourceTimeZones.formatOffset(28800)).isEqualTo("GMT+08:00");
    }

    @Test
    @DisplayName("负偏移与半小时时区都能正确格式化")
    void formatsNegativeAndHalfHourOffsets() {
        assertThat(SourceTimeZones.formatOffset(-18000)).isEqualTo("GMT-05:00");
        assertThat(SourceTimeZones.formatOffset(19800)).isEqualTo("GMT+05:30");
        assertThat(SourceTimeZones.formatOffset(20700)).isEqualTo("GMT+05:45");
    }

    @Test
    @DisplayName("不用 CST 之类有歧义的缩写：必须带 GMT 前缀的数字偏移")
    void neverReturnsAmbiguousAbbreviation() {
        assertThat(SourceTimeZones.formatOffset(28800)).startsWith("GMT");
        assertThat(SourceTimeZones.formatOffset(28800)).doesNotContain("CST");
    }

    @Test
    @DisplayName("配置值：空 → null（自动探测）；合法时区原样保留")
    void normalizesConfiguredTimeZone() {
        assertThat(SourceTimeZones.normalizeConfigured(null)).isNull();
        assertThat(SourceTimeZones.normalizeConfigured("  ")).isNull();
        assertThat(SourceTimeZones.normalizeConfigured(" GMT+08:00 ")).isEqualTo("GMT+08:00");
        assertThat(SourceTimeZones.normalizeConfigured("Asia/Shanghai")).isEqualTo("Asia/Shanghai");
        assertThat(SourceTimeZones.normalizeConfigured("UTC")).isEqualTo("UTC");
    }

    @Test
    @DisplayName("配置值：CST 这类缩写必须被拒绝（否则会在提交后炸在 Debezium 里）")
    void rejectsAmbiguousConfiguredTimeZone() {
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> SourceTimeZones.normalizeConfigured("CST"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("时区");
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> SourceTimeZones.normalizeConfigured("Mars/Base"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
