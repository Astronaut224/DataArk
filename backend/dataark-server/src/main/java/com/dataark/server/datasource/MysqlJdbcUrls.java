package com.dataark.server.datasource;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * MySQL JDBC URL 的唯一构造入口。
 *
 * <p>为什么必须统一：补数（Stream Load 的读侧）与核对（两侧读）如果用不同的 URL 参数，
 * 同一个 TIMESTAMP 会被解释成不同的墙上时间，于是「补数写进去的值」和「核对读出来的值」永远对不上。
 * 真实 E2E 曾出现源 `00:02:17` 被写成 Doris `08:02:17`，根因就是补数侧硬编码了 `serverTimezone=UTC`。
 *
 * <p><b>时区策略</b>：`connectionTimeZone=SERVER` + `forceConnectionTimeZoneToSession=true`
 * + `preserveInstants=false`，即
 * <ul>
 *   <li>TIMESTAMP 按 **MySQL 会话时区**渲染成墙上时间——与运维在 mysql 客户端里看到的一致；</li>
 *   <li>不做「时刻 → JVM 时区」的隐式转换，避免宿主机时区（如 +08）泄漏进数据；</li>
 *   <li>Doris 的 DATETIME 是无时区的墙上时间，因此这样的映射语义才是自洽的。</li>
 * </ul>
 *
 * <p>数据库名只做 URL 编码，**不加反引号**：JDBC URL 的路径段不是 SQL 标识符，
 * 加反引号会被当作库名的一部分（真实缺陷：`Unknown database '`dataark_e2e`'`）。
 */
public final class MysqlJdbcUrls {

    /** 连接参数：字符集、超时、日期行为与上一轮的时区策略。 */
    private static final String PARAMS = "?useUnicode=true"
            + "&characterEncoding=UTF-8"
            + "&useSSL=false"
            + "&allowPublicKeyRetrieval=true"
            + "&connectTimeout=10000"
            + "&socketTimeout=600000"
            + "&zeroDateTimeBehavior=convertToNull"
            + "&tinyInt1isBit=false"
            // 时区策略（见类注释）：这是数据正确性的一部分，不允许各处自行覆盖
            + "&connectionTimeZone=SERVER"
            + "&forceConnectionTimeZoneToSession=true"
            + "&preserveInstants=false";

    private MysqlJdbcUrls() {
    }

    public static String build(String host, int port, String database) {
        return "jdbc:mysql://" + host + ":" + port + "/" + encodePath(database) + PARAMS;
    }

    /** 库名放在 URL 路径里：只做百分号编码，不加引号/反引号。 */
    static String encodePath(String database) {
        if (database == null || database.isEmpty()) {
            return "";
        }
        return URLEncoder.encode(database, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
