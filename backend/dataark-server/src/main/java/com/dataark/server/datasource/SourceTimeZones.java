package com.dataark.server.datasource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;

/**
 * 源库服务器时区探测。
 *
 * <p>为什么必须有它：Flink CDC 的 MySQL source 会把 {@code server-time-zone} 交给 Debezium，
 * Debezium 建连后会用**源库实际偏移**做一次强校验，不一致直接抛
 * {@code ValidationException: The MySQL server has a timezone offset (28800 seconds ahead of UTC)
 * which does not match the configured timezone UTC}。这个异常发生在作业启动阶段，
 * Flink 会按默认策略无限重启，表现为：作业永远 RESTARTING、点“停止”拿不到保存点、
 * 平台卡在 STOPPING 直到超时（现场 2026-12-03 实测）。
 *
 * <p>因此时区不是“可选的调优项”，而是**从源库读出来的事实**。这里用
 * {@code TIMESTAMPDIFF(SECOND, UTC_TIMESTAMP(), NOW())} 取会话偏移：
 * 平台的 JDBC URL 固定 {@code connectionTimeZone=SERVER + forceConnectionTimeZoneToSession=true}
 * （见 {@link MysqlJdbcUrls}），所以会话时区就是服务器时区，差值与 Debezium 的校验口径一致。
 *
 * <p>返回值用 {@code GMT+08:00} 这种**纯偏移**写法：它不依赖时区数据库、
 * 不会被 {@code CST} 这类有歧义的缩写误导（Java 会把 CST 解析成美国中部时间）。
 */
public final class SourceTimeZones {

    /** 无法探测时的兜底值（与历史行为一致）。 */
    public static final String UTC = "UTC";

    private SourceTimeZones() {
    }

    /**
     * 探测源库相对 UTC 的偏移，返回 Debezium 可识别的时区字符串。
     *
     * @throws IllegalStateException 连不上或查询失败（调用方决定是否回退到配置值）
     */
    public static String detect(String host, int port, String database, String username, String password) {
        String url = MysqlJdbcUrls.build(host, port, database);
        try (Connection connection = DriverManager.getConnection(url, username, password);
             Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(
                     "SELECT TIMESTAMPDIFF(SECOND, UTC_TIMESTAMP(), NOW())")) {
            if (!result.next()) {
                throw new IllegalStateException("时区探测没有返回结果");
            }
            return formatOffset(result.getLong(1));
        } catch (SQLException e) {
            throw new IllegalStateException("无法探测源库时区：" + e.getMessage(), e);
        }
    }

    /** 偏移秒数 → {@code UTC} / {@code GMT+08:00} / {@code GMT-05:00} / {@code GMT+05:30}。 */
    static String formatOffset(long seconds) {
        if (seconds == 0) {
            return UTC;
        }
        long abs = Math.abs(seconds);
        long hours = abs / 3600;
        long minutes = (abs % 3600) / 60;
        return String.format(Locale.ROOT, "GMT%s%02d:%02d", seconds < 0 ? "-" : "+", hours, minutes);
    }

    /**
     * 校验并规范化用户配置的时区；空值返回 {@code null}（表示自动探测）。
     *
     * <p>用 {@link java.time.ZoneId} 校验而不是直接透传：
     * {@code CST} 这类缩写有歧义（Java/DB 可能解释成美国中部时间），
     * 与其让 Flink 作业启动后报错，不如在保存数据源时就拒绝并给出示例。
     *
     * @throws IllegalArgumentException 格式不合法
     */
    public static String normalizeConfigured(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.trim();
        try {
            java.time.ZoneId.of(trimmed);
        } catch (java.time.DateTimeException e) {
            throw new IllegalArgumentException("时区格式不合法：" + trimmed
                    + "（示例：GMT+08:00、Asia/Shanghai、UTC；不要用 CST 这类有歧义的缩写）");
        }
        return trimmed;
    }
}
