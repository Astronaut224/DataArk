package com.dataark.server.config;

import com.dataark.engine.flinksql.FlinkSqlL4Validator;
import com.dataark.engine.flinksql.FlinkSqlOfflineCompiler;
import com.dataark.server.task.flinksql.FlinkSqlProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Flink SQL L4（离线编译）装配。
 *
 * <p>功能开关关闭时不加载 Flink/连接器 jar；开关打开但依赖目录缺失时返回
 * “不可用”实现，由校验接口显式返回 {@code L4_UNAVAILABLE}，绝不折叠为通过。
 */
@Configuration
public class FlinkSqlL4Config {

    private static final Logger log = LoggerFactory.getLogger(FlinkSqlL4Config.class);

    @Bean
    public FlinkSqlOfflineCompiler flinkSqlOfflineCompiler(FlinkSqlProperties properties) {
        if (!properties.active()) {
            log.info("Flink SQL 流式任务未启用（dataark.flink-sql.enabled=false）：跳过 L4 初始化");
            return FlinkSqlOfflineCompiler.unavailable("Flink SQL 流式任务功能未启用");
        }
        FlinkSqlOfflineCompiler compiler = FlinkSqlL4Validator.fromEnvironment();
        log.info("Flink SQL 流式任务已启用：L4 依赖来自 DATAARK_ENGINE_FLINK_HOME / DATAARK_ENGINE_FLINK_CDC_HOME");
        return compiler;
    }
}
