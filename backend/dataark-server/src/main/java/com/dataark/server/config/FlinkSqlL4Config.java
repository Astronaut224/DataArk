package com.dataark.server.config;

import com.dataark.engine.flinksql.FlinkSqlL4Validator;
import com.dataark.engine.flinksql.FlinkSqlOfflineCompiler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Flink SQL L4（离线编译）装配。
 *
 * <p>开关改为运行时功能开关（运维中心 → 功能开关，ADR-0066）后，本 Bean 不能再看
 * 启动时的 {@code dataark.flink-sql.enabled}：否则进程以「关闭」启动、管理员随后在页面打开时，
 * L4 会永远停在「未启用」的占位实现上。
 *
 * <p>{@link FlinkSqlL4Validator#fromEnvironment()} 只读环境变量并返回校验器，
 * 真正加载 Flink/连接器 jar 发生在第一次编译（{@code FlinkSqlClasspathCache}）；
 * 依赖目录缺失时返回“不可用”实现，由校验接口显式返回 {@code L4_UNAVAILABLE}，
 * 绝不折叠为通过。是否允许调用由 {@code FlinkSqlGate} 在入口拦截。
 */
@Configuration
public class FlinkSqlL4Config {

    private static final Logger log = LoggerFactory.getLogger(FlinkSqlL4Config.class);

    @Bean
    public FlinkSqlOfflineCompiler flinkSqlOfflineCompiler() {
        FlinkSqlOfflineCompiler compiler = FlinkSqlL4Validator.fromEnvironment();
        log.info("Flink SQL L4 校验器已装配（是否开放由运行时功能开关控制，依赖来自 "
                + "DATAARK_ENGINE_FLINK_HOME / DATAARK_ENGINE_FLINK_CDC_HOME）");
        return compiler;
    }
}
