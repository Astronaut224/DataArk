package com.dataark.server.task;

import static org.assertj.core.api.Assertions.assertThat;

import com.dataark.server.task.run.ParallelismGuardProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 并行度护栏的配置语义。
 *
 * <p>为什么值得单独测：这条护栏直接决定"能不能提交"。并行度 &gt; 1 的静默丢增量根因
 * （缺作业级 checkpoint）已在 2026-12-13 修复，真机验证过 1/2/3/4，因此默认上限从 1 提到 4；
 * 但仍必须守住两条：未配置=4（已验证范围）、配 0/负数=不限制（显式放开）。
 */
class ParallelismGuardPropertiesTest {

    @Test
    @DisplayName("未配置时默认允许到 4（已真机验证的最大并行度）")
    void defaultsToVerifiedCeiling() {
        ParallelismGuardProperties properties = new ParallelismGuardProperties(null);
        assertThat(properties.maxAllowed())
                .isEqualTo(ParallelismGuardProperties.DEFAULT_MAX_PARALLELISM)
                .isEqualTo(ParallelismGuardProperties.VERIFIED_MAX_PARALLELISM);
        assertThat(properties.enabled()).isTrue();
    }

    @Test
    @DisplayName("已验证范围判定：1~4 为已验证，5 起提示未验证")
    void verifiedRange() {
        ParallelismGuardProperties properties = new ParallelismGuardProperties(null);
        assertThat(properties.verified(1)).isTrue();
        assertThat(properties.verified(4)).isTrue();
        assertThat(properties.verified(5)).isFalse();
        assertThat(properties.verified(0)).isFalse();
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
