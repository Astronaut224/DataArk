package com.dataark.server.task.run;

import static org.assertj.core.api.Assertions.assertThat;

import com.dataark.engine.flink.FlinkRestClient;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * S1 安全网的判定口径（**不是 S1 的修复**）。
 *
 * <p>为什么值得单独钉住：这条护栏一旦写错方向，后果是两极的——
 * 该拦不拦 → JM OOM 连带杀掉正在同步的任务；不该拦乱拦 → 一次 REST 抖动把整条流水线停掉。
 * 所以四个分支都必须有测试：余量不足拦、充足放行、取不到不拦、默认关闭。
 */
class JmMetaspaceGuardPropertiesTest {

    private static Optional<FlinkRestClient.MetaspaceUsage> usage(long usedMb, long maxMb) {
        return Optional.of(new FlinkRestClient.MetaspaceUsage(usedMb * 1024 * 1024, maxMb * 1024 * 1024));
    }

    @Test
    @DisplayName("默认关闭：不配置就不启用（启用与否必须是部署时的显式决定）")
    void disabledByDefault() {
        JmMetaspaceGuardProperties props = new JmMetaspaceGuardProperties(null);

        assertThat(props.enabled()).isFalse();
        assertThat(props.minHeadroomMb()).isZero();
    }

    @Test
    @DisplayName("余量按 Max - Used 计算，负数也要如实反映（已超上限时 JVM 已在抛 OOM）")
    void headroomIsMaxMinusUsed() {
        assertThat(usage(255, 640).get().headroomBytes() / (1024 * 1024)).isEqualTo(385);
        assertThat(usage(700, 640).get().headroomBytes()).isNegative();
    }

    @Test
    @DisplayName("配置为正数才启用；负数被夹到 0")
    void onlyPositiveEnables() {
        assertThat(new JmMetaspaceGuardProperties(256L).enabled()).isTrue();
        assertThat(new JmMetaspaceGuardProperties(0L).enabled()).isFalse();
        assertThat(new JmMetaspaceGuardProperties(-5L).minHeadroomMb()).isZero();
    }
}
