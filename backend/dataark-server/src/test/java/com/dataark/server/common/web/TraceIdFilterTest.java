package com.dataark.server.common.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * TraceId 解析规则的单元测试：只接受安全字符集，其余一律替换为新 UUID。
 */
class TraceIdFilterTest {

    @Test
    @DisplayName("合法值原样保留")
    void keepsSafeTraceId() {
        assertThat(TraceIdFilter.resolveTraceId("abcDEF123_-4567")).isEqualTo("abcDEF123_-4567");
    }

    @Test
    @DisplayName("缺失、过短、含空格或特殊字符时生成新 UUID")
    void replacesUnsafeTraceId() {
        assertThat(TraceIdFilter.resolveTraceId(null))
                .matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
        assertThat(TraceIdFilter.resolveTraceId("short"))
                .matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
        assertThat(TraceIdFilter.resolveTraceId("has space 1234"))
                .matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
                .isNotEqualTo("has space 1234");
        assertThat(TraceIdFilter.resolveTraceId("../../etc/passwd"))
                .doesNotContain("..");
    }

    @Test
    @DisplayName("超长值（>64）不被信任")
    void rejectsOverlongTraceId() {
        String overlong = "a".repeat(65);

        assertThat(TraceIdFilter.resolveTraceId(overlong)).isNotEqualTo(overlong);
    }
}
