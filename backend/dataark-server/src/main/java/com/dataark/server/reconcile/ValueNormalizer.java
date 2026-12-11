package com.dataark.server.reconcile;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Base64;

/**
 * 值规范化：把 JDBC 取出的值变成**可比较、可比较、可复现的文本**。
 *
 * <p>为什么必须有它：同一条数据经过 MySQL → Flink CDC → Doris 后，JDBC 读出来的 Java 类型常常不同：
 * <ul>
 *   <li>{@code DECIMAL(10,2)} 在 MySQL 是 {@code BigDecimal("1.50")}，Doris 可能给 {@code 1.5}；</li>
 *   <li>时间在源端是 {@code Timestamp}，在 Doris 可能给 {@code LocalDateTime} 或字符串；</li>
 *   <li>数值列可能一边给 {@code Long}、一边给 {@code Integer} 或字符串 {@code "123"}；</li>
 *   <li>二进制列给 {@code byte[]}。</li>
 * </ul>
 *
 * <p>策略：**能按语义等价的就归一**，宁可漏报差异（false negative 由抽样原文兜底）也不要
 * 制造大量假差异（false positive 会让核对失去可信度）。因此：
 * <ul>
 *   <li>数值：去掉多余的尾随 0（{@code 1.50 == 1.5}），但保留精度语义（{@code 1} 与 {@code 1.0} 视为相等）；</li>
 *   <li>时间：统一成 {@code yyyy-MM-dd HH:mm:ss[.SSS]} 文本，秒以下有值才带毫秒；</li>
 *   <li>字符串：**原样保留**——不 {@code trim}、不折叠大小写（精确比较）。这是刻意的：
 *       一旦忽略大小写/空白，{@code UPPER()} 等计算列算错时会被判成「一致」；</li>
 *   <li>布尔：{@code Boolean} 归一到 {@code true/false}；整数 {@code 1/0} **不**当作布尔
 *       （混同会制造假差异，二者判为不一致）；</li>
 *   <li>二进制：转 Base64（文本可存、可肉眼比对）；</li>
 *   <li>{@code null} 统一为 {@code null}（与空串 {@code ""} **不同**，这是真实差异）。</li>
 * </ul>
 */
public final class ValueNormalizer {

    private static final DateTimeFormatter DATE_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter DATE_TIME_MILLIS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    private ValueNormalizer() {
    }

    /** 规范化任意 JDBC 值；{@code null} 原样返回。 */
    public static String normalize(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof String text) {
            return text;
        }
        if (value instanceof BigDecimal decimal) {
            return normalizeDecimal(decimal);
        }
        if (value instanceof java.math.BigInteger integer) {
            return integer.toString();
        }
        if (value instanceof Byte || value instanceof Short
                || value instanceof Integer || value instanceof Long) {
            return value.toString();
        }
        if (value instanceof Float || value instanceof Double) {
            // 浮点用 BigDecimal 承接，避免 0.1+0.2 之类的二进制误差进入比对
            double number = ((Number) value).doubleValue();
            if (Double.isNaN(number) || Double.isInfinite(number)) {
                return String.valueOf(number);
            }
            // Float 必须用**自身的最短十进制表示**（Float.toString）再归一：
            // 直接 (double) 0.1f 会得到 0.10000000149011612，与同一十进制值的 Double 0.1
            // 归一结果不同 → 对「MySQL FLOAT ↔ Doris DOUBLE」这种结构检查明确放行的映射
            // 逐行报假差异（实测：0.1f → "0.10000000149011612"）。
            BigDecimal decimal = value instanceof Float single
                    ? new BigDecimal(Float.toString(single))
                    : BigDecimal.valueOf(number);
            return normalizeDecimal(decimal);
        }
        if (value instanceof Boolean bool) {
            return bool.toString();
        }
        if (value instanceof Timestamp timestamp) {
            // Timestamp.toInstant() **已经带完整纳秒**（JDK 实测：.123456789 → instant .123456789Z）。
            // 曾经在这里再叠加 getNanos() % 1_000_000，等于把亚毫秒部分算两次：
            //   .123999 → .124998（渲染成 .124，正确是 .123）；.999999 → 进位到下一秒的 .000。
            // 后果是同一墙上时间「源端 TIMESTAMP 读成 Timestamp、目标端 DATETIME 读成 LocalDateTime」
            // 归一文本不同 → 逐行假差异。见 ReconcileTimeSemanticsTest 的回归用例。
            return normalizeInstant(timestamp.toInstant());
        }
        if (value instanceof java.sql.Date date) {
            return date.toLocalDate().toString();
        }
        if (value instanceof java.sql.Time time) {
            return time.toLocalTime().format(DateTimeFormatter.ofPattern("HH:mm:ss"));
        }
        if (value instanceof LocalDateTime dateTime) {
            return normalizeLocalDateTime(dateTime);
        }
        if (value instanceof LocalDate date) {
            return date.toString();
        }
        if (value instanceof LocalTime time) {
            return time.format(DateTimeFormatter.ofPattern("HH:mm:ss"));
        }
        if (value instanceof Instant instant) {
            return normalizeInstant(instant);
        }
        if (value instanceof OffsetDateTime offsetDateTime) {
            return normalizeLocalDateTime(offsetDateTime.atZoneSameInstant(ZoneId.systemDefault())
                    .toLocalDateTime());
        }
        if (value instanceof byte[] bytes) {
            return Base64.getEncoder().encodeToString(bytes);
        }
        return value.toString();
    }

    /** {@code 1.50} → {@code 1.5}；{@code 1.0} → {@code 1}；{@code 0E-10} → {@code 0}。 */
    static String normalizeDecimal(BigDecimal decimal) {
        BigDecimal stripped = decimal.stripTrailingZeros();
        if (stripped.scale() < 0) {
            stripped = stripped.setScale(0);
        }
        // toPlainString 避免科学计数法（1E+3 与 1000 应当相等）
        return stripped.toPlainString();
    }

    private static String normalizeLocalDateTime(LocalDateTime dateTime) {
        boolean hasMillis = dateTime.getNano() != 0;
        return hasMillis ? dateTime.format(DATE_TIME_MILLIS) : dateTime.format(DATE_TIME);
    }

    /**
     * {@code Timestamp}/{@code Instant} 按**系统时区**渲染成文本（与人在 Doris/MySQL 客户端里看到的一致）。
     *
     * <p>时区口径（不要在这里随手改成 UTC）：Doris 的 {@code DATETIME} 是无时区的墙上时间，
     * 源端 {@code TIMESTAMP} 经 Connector/J（{@code connectionTimeZone=SERVER}）读出的是**瞬时**，
     * 必须按「墙上时间」渲染才和目标端可比。因此渲染用 JVM 默认时区 ——
     * 前提是 JVM 时区与 MySQL 会话时区一致；不一致时会整体偏移（ADR-0016 的「+8h」同类问题），
     * 该依赖由 {@code ReconcileTimeSemanticsTest#timestampRenderingFollowsJvmDefaultZone} 显式锁定。
     *
     * @param instant 瞬时（{@link Timestamp#toInstant()} 已包含毫秒以下的纳秒，不要再额外叠加）
     */
    private static String normalizeInstant(Instant instant) {
        LocalDateTime dateTime = LocalDateTime.ofInstant(instant, ZoneId.systemDefault());
        return normalizeLocalDateTime(dateTime);
    }

    /** 空串与 null 语义不同：这里只用于「展示层」判断是否需要提示，不参与相等比较。 */
    public static boolean isBlank(String value) {
        return value == null || value.isEmpty();
    }

    /** 稳定哈希：用于判断「同键两行是否完全一致」，只需要相等性，不需要可逆。 */
    public static String hashOf(java.util.List<String> normalizedValues) {
        StringBuilder builder = new StringBuilder();
        for (String value : normalizedValues) {
            if (value == null) {
                builder.append('\u0000'); // 用不可能出现在文本里的分隔，避免 "ab|c" 与 "a|bc" 混淆
            } else {
                builder.append(value);
            }
            builder.append('\u0001');
        }
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(builder.toString().getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(hash);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
