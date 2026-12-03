package com.dataark.server.datasource;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * JDBC URL 构造测试。
 *
 * <p>两个真实缺陷的回归护栏：
 * <ol>
 *   <li>库名加反引号 → {@code Unknown database '`db`'}；</li>
 *   <li>补数侧硬编码 {@code serverTimezone=UTC} → TIMESTAMP 写入 Doris 后整体 +8 小时。</li>
 * </ol>
 */
class MysqlJdbcUrlsTest {

    @Test
    @DisplayName("库名原样进入路径，不加反引号/引号")
    void doesNotQuoteDatabase() {
        String url = MysqlJdbcUrls.build("127.0.0.1", 3306, "dataark_e2e");

        assertThat(url).startsWith("jdbc:mysql://127.0.0.1:3306/dataark_e2e?");
        assertThat(url).doesNotContain("`");
    }

    @Test
    @DisplayName("时区策略固定：按 MySQL 会话时区解释 TIMESTAMP，不依赖宿主机时区")
    void pinsTimezonePolicy() {
        String url = MysqlJdbcUrls.build("db.local", 3307, "demo");

        assertThat(url).contains("connectionTimeZone=SERVER")
                .contains("forceConnectionTimeZoneToSession=true")
                .contains("preserveInstants=false")
                .doesNotContain("serverTimezone=UTC");
    }

    @Test
    @DisplayName("库名做百分号编码（空格/中文不会破坏 URL）")
    void encodesDatabaseName() {
        assertThat(MysqlJdbcUrls.encodePath("my db")).isEqualTo("my%20db");
        assertThat(MysqlJdbcUrls.build("h", 1, "my db")).contains("/my%20db?");
    }

    @Test
    @DisplayName("超时/日期行为等基础参数齐全")
    void hasBaseParams() {
        String url = MysqlJdbcUrls.build("h", 1, "d");

        assertThat(url).contains("connectTimeout=10000")
                .contains("socketTimeout=600000")
                .contains("zeroDateTimeBehavior=convertToNull")
                .contains("characterEncoding=UTF-8");
    }
}
