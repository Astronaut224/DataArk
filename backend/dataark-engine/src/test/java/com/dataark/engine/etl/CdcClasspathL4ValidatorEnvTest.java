package com.dataark.engine.etl;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * L4 校验器的**部署形态**约定。
 *
 * <p>为什么值得单独钉住：2026-12-11 真机联调时，平台容器里配的是
 * {@code DATAARK_ENGINE_FLINK_HOME}，而 {@code fromEnvironment()} 只读 {@code FLINK_HOME}，
 * 于是 L4 拿不到 Flink 运行时类，报的是
 * {@code NoClassDefFoundError: org/apache/flink/api/common/io/ParseException}——
 * 表象像"CDC 版本不兼容"，根因只是少读了一个环境变量。这类缺陷单元测试抓不到真实
 * classpath，但**能钉住回退顺序**，避免再退化成只认一个变量。
 */
class CdcClasspathL4ValidatorEnvTest {

    @Test
    @DisplayName("Flink 目录：平台配置优先于 FLINK_HOME")
    void platformHomeWins() {
        assertThat(CdcClasspathL4Validator.firstNonBlank("/opt/flink-1.20.1", "/opt/flink"))
                .isEqualTo("/opt/flink-1.20.1");
    }

    @Test
    @DisplayName("平台配置缺失时回退到 FLINK_HOME（容器里常见只有它）")
    void fallsBackToFlinkHome() {
        assertThat(CdcClasspathL4Validator.firstNonBlank(null, "/opt/flink")).isEqualTo("/opt/flink");
        assertThat(CdcClasspathL4Validator.firstNonBlank("   ", "/opt/flink")).isEqualTo("/opt/flink");
    }

    @Test
    @DisplayName("两者都没有时返回 null（由调用方按\"不可用\"处理，而不是报错挡启动）")
    void bothMissing() {
        assertThat(CdcClasspathL4Validator.firstNonBlank(null, null)).isNull();
        // 全是空白也等同于没配：否则 Path.of("  ") 会抛 InvalidPathException，把启动搞崩
        assertThat(CdcClasspathL4Validator.firstNonBlank("", "  ")).isNull();
    }
}
