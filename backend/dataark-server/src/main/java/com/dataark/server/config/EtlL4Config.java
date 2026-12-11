package com.dataark.server.config;

import com.dataark.engine.etl.CdcClasspathL4Validator;
import com.dataark.engine.etl.L4Validator;
import com.dataark.server.task.etl.EtlProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * L4（Flink CDC 离线编译校验）装配。
 *
 * <p>关键约定：**类加载器进程级复用**。P1 实测（tests/etl-l4/LoaderProbe）每新建一个
 * {@code URLClassLoader} 会泄漏约 19 MB Metaspace / 3100 个类且 GC 回收不掉；
 * 复用后 25 轮完全持平。这里的 L4Validator 是单例 Bean，且引擎内部还有
 * {@code CdcClassLoaderCache} 兜底，双重保证不会因重复创建而泄漏。
 *
 * <p>找不到 CDC 依赖时返回"不可用"实现（{@link L4Validator#unavailable()}），
 * 而不是让应用启动失败：校验时会显式报"未验证"，是否符合策略由 {@link EtlProperties#l4Required()} 决定。
 */
@Configuration
public class EtlL4Config {

    private static final Logger log = LoggerFactory.getLogger(EtlL4Config.class);

    @Bean
    public L4Validator etlL4Validator(EtlProperties properties) {
        if (!properties.etlEnabled()) {
            // ETL 关闭时不加载 CDC jar：既省资源，也避免在生产环境无谓地引入 CDC 依赖
            log.info("ETL 未启用（dataark.etl.enabled=false）：跳过 L4 校验器初始化");
            return L4Validator.unavailable();
        }
        L4Validator validator = CdcClasspathL4Validator.fromEnvironment();
        log.info("ETL 已启用：L4 校验策略={}（DATAARK_ENGINE_FLINK_CDC_HOME={}）",
                properties.l4Required() ? "required" : "off",
                System.getenv("DATAARK_ENGINE_FLINK_CDC_HOME") == null ? "未配置" : "已配置");
        return validator;
    }
}
