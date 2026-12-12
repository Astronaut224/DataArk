package com.dataark.server.task;

import static org.assertj.core.api.Assertions.assertThat;

import com.dataark.server.task.run.ParallelismGuardProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 并行度护栏的配置语义。
 *
 * <p>为什么值得单独测：这条护栏直接决定"能不能提交"，默认值写错就会要么放行丢数据的配置、
 * 要么把所有人卡死。三个边界必须钉住：未配置=1、配 0/负数=不限制、配 N=按 N 放行。
 */
class ParallelismGuardPropertiesTest {

    @Test
    @DisplayName("未配置时默认只允许 1（当前唯一被证明不丢增量的配置）")
    void defaultsToOne() {
        ParallelismGuardProperties properties = new ParallelismGuardProperties(null);
        assertThat(properties.maxAllowed()).isEqualTo(1);
        assertThat(properties.enabled()).isTrue();
    }

    @Test
    @DisplayName("配 0 表示不限制（留给根因修复后放开）")
    void zeroDisables() {
        ParallelismGuardProperties properties = new ParallelismGuardProperties(0);
        assertThat(properties.enabled()).isFalse();
    }

    @Test
    @DisplayName("配正数时按该值放行")
    void honoursConfiguredValue() {
        ParallelismGuardProperties properties = new ParallelismGuardProperties(4);
        assertThat(properties.maxAllowed()).isEqualTo(4);
        assertThat(properties.enabled()).isTrue();
    }
}
