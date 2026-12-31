package com.dataark.server.config;

import com.dataark.engine.etl.CdcClasspathL4Validator;
import com.dataark.engine.etl.L4Validator;
import com.dataark.server.task.etl.EtlProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import java.util.function.Supplier;

/**
 * L4（Flink CDC 离线编译校验）装配。
 *
 * <p>关键约定：**类加载器进程级复用**。P1 实测（tests/etl-l4/LoaderProbe）每新建一个
 * {@code URLClassLoader} 会泄漏约 19 MB Metaspace / 3100 个类且 GC 回收不掉；
 * 复用后 25 轮完全持平。这里的 L4Validator 是单例 Bean，且引擎内部还有
 * {@code CdcClassLoaderCache} 兜底，双重保证不会因重复创建而泄漏。
 *
 * <p>装配本身不再依赖启动期的 {@code dataark.etl.enabled}：运行时开关可以在页面打开 ETL，
 * 因此这里始终按环境变量装配；真正的 CDC 依赖在首次校验时才加载。
 * 找不到 CDC 依赖时返回"不可用"实现（{@link L4Validator#unavailable()}），
 * 而不是让应用启动失败：校验时会显式报"未验证"，是否符合策略由 {@link EtlProperties#l4Required()} 决定。
 */
@Configuration
public class EtlL4Config {

    private static final Logger log = LoggerFactory.getLogger(EtlL4Config.class);

    @Bean
    public L4Validator etlL4Validator(EtlProperties properties) {
        return validatorFrom(CdcClasspathL4Validator::fromEnvironment, properties);
    }

    /**
     * 装配缝隙：只按环境变量/注入工厂取得校验器，**不读启动期的 ETL 开关**。
     * 这样启动时关闭、运行时在页面打开 ETL 后，L4 仍然可用；依赖缺失时由校验器如实返回不可用。
     */
    static L4Validator validatorFrom(Supplier<L4Validator> factory, EtlProperties properties) {
        L4Validator validator = factory.get();
        log.info("ETL L4 校验器已装配：策略={}（DATAARK_ENGINE_FLINK_CDC_HOME={}）；"
                        + "是否开放由运行时功能开关 etl 决定",
                properties.l4Required() ? "required" : "off",
                System.getenv("DATAARK_ENGINE_FLINK_CDC_HOME") == null ? "未配置" : "已配置");
        return validator;
    }
}
