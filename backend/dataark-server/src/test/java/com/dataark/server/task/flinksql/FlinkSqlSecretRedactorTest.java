package com.dataark.server.task.flinksql;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 运行消息/日志/运行器输出的口令脱敏。 */
class FlinkSqlSecretRedactorTest {

    @Test
    @DisplayName("SQL 字面量、JSON 字段、key=value 与已知口令都被替换")
    void redactsCommonSecretForms() {
        String text = """
                CREATE TABLE x ('password' = 'pa''ss', 'username' = 'ark');
                {"password":"json-secret","host":"db"}
                error password=plain-secret; host=db
                known source-password and sink-password
                """;
        String redacted = FlinkSqlSecretRedactor.redact(text,
                "source-password", "sink-password");
        assertThat(redacted)
                .contains("'password' = '******'")
                .contains("\"password\":\"******\"")
                .contains("password=******")
                .doesNotContain("pa''ss")
                .doesNotContain("json-secret")
                .doesNotContain("plain-secret")
                .doesNotContain("source-password")
                .doesNotContain("sink-password");
    }

    @Test
    @DisplayName("tail 只保留末尾且不溢出")
    void tailLimitsLength() {
        assertThat(FlinkSqlSecretRedactor.tail("  abcdef  ", 4)).isEqualTo("cdef");
        assertThat(FlinkSqlSecretRedactor.tail("abc", 10)).isEqualTo("abc");
    }
}
