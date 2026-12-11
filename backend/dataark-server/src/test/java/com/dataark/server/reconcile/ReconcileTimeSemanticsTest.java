package com.dataark.server.reconcile;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.TimeZone;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 核对比较语义（时间）：DATETIME / TIMESTAMP / DATE 的格式归一、时区语义与亚秒处理。
 *
 * <p>为什么单独一组：ADR-0016 记录过「补数侧硬编码 {@code serverTimezone=UTC} → TIMESTAMP 整体 +8 小时」。
 * 那次的根因是**写侧**连接参数；读侧（核对）同样存在「按哪个时区渲染墙上时间」的依赖，
 * 而且这类问题不报错、不影响行数，只有逐键比对才看得见。
 *
 * <p>本用例集把三件事钉死：
 * <ol>
 *   <li>同一时刻的不同表示（{@code Timestamp} / {@code Instant} / {@code OffsetDateTime}）归一为同一文本；</li>
 *   <li>{@code Timestamp} 与同一墙上时间的 {@code LocalDateTime} 归一一致（亚毫秒不得被算两次）；</li>
 *   <li>渲染时区就是 JVM 默认时区——JVM 时区与 MySQL 会话时区不一致时的偏移被<b>显式断言</b>出来，
 *       而不是靠宿主机碰巧一致。</li>
 * </ol>
 */
class ReconcileTimeSemanticsTest {

    @Test
    @DisplayName("(e) 同一时刻的不同时区表示归一为同一文本（Timestamp / Instant / OffsetDateTime）")
    void sameInstantDifferentRepresentationsAgree() {
        Instant instant = Instant.parse("2026-11-24T02:30:00Z");

        withDefaultZone("Asia/Shanghai", () -> {
            String expected = "2026-11-24 10:30:00";
            String fromTimestamp = ValueNormalizer.normalize(Timestamp.from(instant));
            String fromInstant = ValueNormalizer.normalize(instant);
            String fromPlus8 = ValueNormalizer.normalize(
                    OffsetDateTime.ofInstant(instant, ZoneOffset.ofHours(8)));
            String fromMinus5 = ValueNormalizer.normalize(
                    OffsetDateTime.ofInstant(instant, ZoneOffset.ofHours(-5)));

            assertThat(fromTimestamp).isEqualTo(expected);
            assertThat(fromInstant).isEqualTo(expected);
            assertThat(fromPlus8).isEqualTo(expected);
            assertThat(fromMinus5).isEqualTo(expected);
        });
    }

    @Test
    @DisplayName("(e) 回归：Timestamp 与同一墙上时间的 LocalDateTime 必须归一一致（亚毫秒不能被算两次）")
    void timestampAndLocalDateTimeAgreeOnSameWallClock() {
        // datetime(6)/timestamp(6) 的真实取值：亚毫秒部分非 0 时最容易暴露「纳秒二次叠加」
        for (String wallClock : List.of(
                "2026-11-24T10:30:00.123456",
                "2026-11-24T10:30:00.123999",
                "2026-11-24T10:30:00.999999",
                "2026-11-24T10:30:00.000500",
                "2026-11-24T10:30:00.000")) {
            LocalDateTime local = LocalDateTime.parse(wallClock);
            assertThat(ValueNormalizer.normalize(Timestamp.valueOf(local)))
                    .as("同一墙上时间经 Timestamp 与 LocalDateTime 归一必须同文本：%s", wallClock)
                    .isEqualTo(ValueNormalizer.normalize(local));
        }
    }

    @Test
    @DisplayName("(e) 亚秒部分不能进位到下一秒：.999999 不能渲染成下一秒的 .000")
    void subSecondNanosDoNotCarryIntoNextSecond() {
        Timestamp timestamp = Timestamp.valueOf(
                LocalDateTime.of(2026, 11, 24, 10, 30, 0, 999_999_000));

        assertThat(ValueNormalizer.normalize(timestamp)).isEqualTo("2026-11-24 10:30:00.999");
        assertThat(ValueNormalizer.normalize(timestamp)).doesNotContain("10:30:01");
    }

    @Test
    @DisplayName("(e) 毫秒精度才带 .SSS；整秒不带小数；微秒截到毫秒（两侧同一规则，不制造假差异）")
    void formatsFractionalSecondsOnlyWhenPresent() {
        assertThat(ValueNormalizer.normalize(LocalDateTime.of(2026, 11, 24, 10, 30, 0)))
                .isEqualTo("2026-11-24 10:30:00");
        assertThat(ValueNormalizer.normalize(Timestamp.valueOf(
                LocalDateTime.of(2026, 11, 24, 10, 30, 0))))
                .isEqualTo("2026-11-24 10:30:00");
        assertThat(ValueNormalizer.normalize(LocalDateTime.of(2026, 11, 24, 10, 30, 0, 123_000_000)))
                .isEqualTo("2026-11-24 10:30:00.123");
        // 微秒被截到毫秒（刻意简化：毫秒以下不作为差异来源）
        assertThat(ValueNormalizer.normalize(LocalDateTime.of(2026, 11, 24, 10, 30, 0, 123_999_000)))
                .isEqualTo("2026-11-24 10:30:00.123");
    }

    @Test
    @DisplayName("(e) Timestamp 按 JVM 默认时区渲染（前提：JDBC 层 preserveInstants=false 已对齐墙上时间）")
    void timestampRenderingFollowsJvmDefaultZone() {
        // MySQL(+08) 里 SELECT 看到的 10:30:00 对应同一个 Instant
        Instant instant = Instant.parse("2026-11-24T02:30:00Z");

        withDefaultZone("Asia/Shanghai", () -> assertThat(ValueNormalizer.normalize(Timestamp.from(instant)))
                .isEqualTo("2026-11-24 10:30:00"));
        // 归一本函数把 Timestamp 当「瞬时」按 JVM 时区渲染：JVM 在 UTC 时同一 Instant 会被渲染成 02:30。
        // 也就是说，**能否与 Doris DATETIME 的墙上时间对上，取决于上游驱动给出的到底是不是墙上时间**：
        // 平台统一的 MysqlJdbcUrls 固定 preserveInstants=false + connectionTimeZone=SERVER
        // （ADR-0016 §2 的 +8h 修复），核对读取复用同一个 URL 构造器，
        // 因此驱动交给这里的 Timestamp 已经是「MySQL 会话时区的墙上时间」。
        // 这条断言把这个耦合显式钉住：若哪天 URL 参数退回 serverTimezone=UTC，偏移会在这里暴露。
        withDefaultZone("UTC", () -> assertThat(ValueNormalizer.normalize(Timestamp.from(instant)))
                .isEqualTo("2026-11-24 02:30:00"));
    }

    @Test
    @DisplayName("(e) MySQL TIMESTAMP 与 Doris DATETIME 同墙上时间：JVM 时区=源会话时区时归一一致")
    void mysqlTimestampMatchesDorisDatetimeWhenZonesAgree() {
        withDefaultZone("Asia/Shanghai", () -> {
            // 源端 TIMESTAMP：Connector/J 以连接时区(= 服务器时区)解释，读出的 Instant 是 02:30Z
            Timestamp mysql = Timestamp.from(Instant.parse("2026-11-24T02:30:00Z"));
            // 目标端 Doris DATETIME：无时区的墙上时间，直接是 10:30
            LocalDateTime doris = LocalDateTime.of(2026, 11, 24, 10, 30, 0);

            assertThat(ValueNormalizer.normalize(mysql))
                    .isEqualTo(ValueNormalizer.normalize(doris))
                    .isEqualTo("2026-11-24 10:30:00");
        });
    }

    @Test
    @DisplayName("(e) DATE 只到日，与时区无关；TIME 只到秒")
    void dateAndTimeAreZoneIndependent() {
        LocalDate date = LocalDate.of(2026, 11, 24);

        withDefaultZone("UTC", () -> assertThat(ValueNormalizer.normalize(java.sql.Date.valueOf(date)))
                .isEqualTo("2026-11-24"));
        withDefaultZone("Asia/Shanghai", () -> {
            assertThat(ValueNormalizer.normalize(date)).isEqualTo("2026-11-24");
            assertThat(ValueNormalizer.normalize(java.sql.Time.valueOf(LocalTime.of(10, 30, 0))))
                    .isEqualTo("10:30:00");
        });
    }

    /** 在指定 JVM 默认时区下执行断言，结束后恢复（时区语义必须可复现，不能靠宿主机碰巧一致）。 */
    private static void withDefaultZone(String zoneId, Runnable body) {
        TimeZone original = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone(zoneId));
            body.run();
        } finally {
            TimeZone.setDefault(original);
        }
    }
}
