package com.dataark.server.metadata;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;

/**
 * 由 MIN/MAX 推导补数/核对的建议区间（纯函数，便于单测）。
 *
 * <p>规则必须与 {@code BackfillPlanner} 的谓词一致：**左闭右开**。
 * 因此结束值要「大于最大值」：整数 +1，时间 +1 秒（同秒内的毫秒行也能被包含）。
 */
public final class BoundSuggestions {

    /** 与补数/核对的 ISO 时间字面量一致。 */
    private static final DateTimeFormatter ISO_SECONDS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    private BoundSuggestions() {
    }

    /** 数字：起始取 min，结束取 max+1（无法解析为 long 时返回 null，避免给出错误区间）。 */
    public static String[] numeric(String min, String max) {
        if (min == null || max == null) {
            return null;
        }
        try {
            long low = Long.parseLong(min.trim());
            long high = Long.parseLong(max.trim());
            if (high == Long.MAX_VALUE) {
                return null;
            }
            return new String[] {Long.toString(low), Long.toString(high + 1)};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 时间：起始取 min，结束取 max+1 秒，并统一格式化为 {@code yyyy-MM-ddTHH:mm:ss}
     * （补数与核对的字面量格式；MySQL 的 {@code yyyy-MM-dd HH:mm:ss} 也接受）。
     */
    public static String[] time(String min, String max) {
        if (min == null || max == null) {
            return null;
        }
        try {
            LocalDateTime low = parse(min);
            LocalDateTime high = parse(max);
            return new String[] {low.format(ISO_SECONDS), high.plusSeconds(1).format(ISO_SECONDS)};
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** 兼容 {@code 2026-12-03 10:00:00}、{@code 2026-12-03T10:00:00} 与带小数秒的写法。 */
    static LocalDateTime parse(String value) {
        String text = value.trim().replace(' ', 'T');
        if (text.length() >= 19) {
            return LocalDateTime.parse(text.substring(0, 19));
        }
        if (text.length() == 10) {
            return LocalDate.parse(text).atStartOfDay();
        }
        return LocalDateTime.parse(text);
    }
}
