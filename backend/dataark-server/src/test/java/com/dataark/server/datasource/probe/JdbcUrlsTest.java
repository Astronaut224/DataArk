package com.dataark.server.datasource.probe;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class JdbcUrlsTest {

    private static final ProbeProperties PROPERTIES = new ProbeProperties(1500, 2000, 1500, false);

    @Test
    @DisplayName("URL 只包含服务端拼装字段，不含任何凭据")
    void buildsUrlWithoutCredentials() {
        String url = JdbcUrls.build("127.0.0.1", 3306, "demo", PROPERTIES);

        assertThat(url).isEqualTo("jdbc:mysql://127.0.0.1:3306/demo"
                + "?connectTimeout=1500&socketTimeout=2000"
                + "&allowLoadLocalInfile=false&allowUrlInLocalInfile=false"
                + "&autoDeserialize=false&allowPublicKeyRetrieval=false");
        assertThat(url).doesNotContain("password").doesNotContain("user=");
    }

    @Test
    @DisplayName("库名为空时仍保留路径分隔符，避免端口被误解析")
    void keepsPathSeparatorWhenDatabaseMissing() {
        String url = JdbcUrls.build("doris-fe", 9030, "", PROPERTIES);

        assertThat(url).startsWith("jdbc:mysql://doris-fe:9030/?connectTimeout=");
    }
}
