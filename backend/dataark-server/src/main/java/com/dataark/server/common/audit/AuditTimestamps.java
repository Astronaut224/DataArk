package com.dataark.server.common.audit;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.Locale;

/**
 * 审计时间戳的**唯一**格式化入口（B11）。
 *
 * <p>为什么不用 {@code Instant.toString()}：它按「最短可表达精度」输出，
 * 同一个字段会得到 0/3/6/9 位小数混排（{@code …:47Z}、{@code …:47.123Z}、{@code …:47.123456789Z}）。
 * 而审计查询按字符串比较 {@code created_at} 做时间范围过滤与排序 ——
 * 宽度不一致时字典序与时间序不等价（{@code …:47Z} 会排在 {@code …:47.123Z} **之后**，
 * 但实际时间更早）。
 *
 * <p>固定 **9 位小数 + UTC + {@code Z}** 后总长恒为 30，字典序 == 时间序：
 * 时间范围过滤与排序都能直接用索引，不需要用函数包裹列。
 */
public final class AuditTimestamps {

    /** 固定 9 位小数的 UTC 形式，长度恒为 30。 */
    private static final DateTimeFormatter FIXED_NANOS_UTC =
            new DateTimeFormatterBuilder().appendInstant(9).toFormatter(Locale.ROOT);

    private AuditTimestamps() {
    }

    /** 写入与比较统一使用此形式（例：{@code 2026-11-24T11:32:47.123456789Z}）。 */
    public static String format(Instant instant) {
        return FIXED_NANOS_UTC.format(instant);
    }

    public static String now() {
        return format(Instant.now());
    }

    /**
     * 把用户输入解析成固定宽度形式，供范围过滤直接做字符串比较。
     *
     * @throws java.time.format.DateTimeParseException 输入不是合法 ISO-8601 时刻
     */
    public static String canonical(String isoInstant) {
        return format(Instant.parse(isoInstant.trim()));
    }
}
