package com.dataark.server.query;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.HexFormat;

/**
 * JDBC 值 → JSON 值的转换（ADR-0042 §5）。
 *
 * <p>这个类的存在理由是"看起来对、其实是错的"展示：
 * <ul>
 *   <li>{@code BIGINT} 雪花 ID、{@code DECIMAL(20,4)} 金额超过 2^53-1 后，JS 的 number 会静默丢精度
 *       ——所以大数一律转字符串；</li>
 *   <li>{@code DATETIME} 是无时区的墙上时间，再套一层 JVM 时区转换就会整体偏移 8 小时
 *       ——所以直接用驱动给出的 LocalDateTime，不做二次转换；</li>
 *   <li>{@code BLOB} 当文本渲染会产生乱码与控制字符——转十六进制预览；</li>
 *   <li>{@code NULL} 与空串在页面上必须能区分，否则"没填"和"填了空"看起来一样。</li>
 * </ul>
 */
final class JdbcValueConverter {

    /** JS Number.MAX_SAFE_INTEGER：超过它的整数转字符串，避免前端静默失真。 */
    private static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;

    /** 二进制预览的最大字节数：再多也只是噪音，界面显示"前 N 字节 + 总长度"即可。 */
    private static final int BINARY_PREVIEW_BYTES = 64;

    private JdbcValueConverter() {
    }

    /**
     * 转换后的单元格。
     *
     * @param value     可直接序列化为 JSON 的值（{@code null} 表示 SQL NULL）
     * @param truncated 该单元格是否因长度上限被截断
     */
    record Cell(Object value, boolean truncated) {

        static Cell of(Object value) {
            return new Cell(value, false);
        }
    }

    static Cell convert(Object raw, int maxChars) {
        if (raw == null) {
            return Cell.of(null);
        }
        if (raw instanceof BigDecimal decimal) {
            return Cell.of(decimal.toPlainString());
        }
        if (raw instanceof BigInteger integer) {
            return integer.bitLength() <= 53 ? Cell.of(integer.longValue()) : Cell.of(integer.toString());
        }
        if (raw instanceof Long value) {
            return Math.abs(value) <= MAX_SAFE_INTEGER ? Cell.of(value) : Cell.of(value.toString());
        }
        if (raw instanceof Integer || raw instanceof Short || raw instanceof Byte) {
            return Cell.of(((Number) raw).intValue());
        }
        if (raw instanceof Double || raw instanceof Float) {
            double value = ((Number) raw).doubleValue();
            // NaN/Infinity 不是合法 JSON，转字符串交给前端显示
            return Double.isFinite(value) ? Cell.of(value) : Cell.of(String.valueOf(value));
        }
        if (raw instanceof Boolean value) {
            return Cell.of(value);
        }
        if (raw instanceof byte[] bytes) {
            return binaryPreview(bytes);
        }
        if (raw instanceof Timestamp timestamp) {
            // 驱动已按连接的时区策略给出墙上时间，这里只格式化，不再换算
            LocalDateTime local = timestamp.toLocalDateTime();
            return Cell.of(local.toString().replace('T', ' '));
        }
        if (raw instanceof java.sql.Date date) {
            LocalDate local = date.toLocalDate();
            return Cell.of(local.toString());
        }
        if (raw instanceof Time time) {
            LocalTime local = time.toLocalTime();
            return Cell.of(local.toString());
        }
        if (raw instanceof OffsetDateTime offset) {
            return Cell.of(offset.toString());
        }
        if (raw instanceof LocalDateTime || raw instanceof LocalDate || raw instanceof LocalTime) {
            return Cell.of(raw.toString().replace('T', ' '));
        }
        return truncate(String.valueOf(raw), maxChars);
    }

    static Cell binaryPreview(byte[] bytes) {
        int length = Math.min(bytes.length, BINARY_PREVIEW_BYTES);
        String hex = HexFormat.of().formatHex(bytes, 0, length);
        String preview = "0x" + hex + (bytes.length > length ? "…(" + bytes.length + " 字节)" : "");
        return new Cell(preview, bytes.length > length);
    }

    static Cell truncate(String text, int maxChars) {
        if (text == null) {
            return Cell.of(null);
        }
        if (text.length() <= maxChars) {
            return Cell.of(text);
        }
        return new Cell(text.substring(0, maxChars) + "…（已截断，共 " + text.length() + " 字符）", true);
    }
}
