package com.dataark.server.config;

import com.dataark.server.auth.sso.SsoProperties;
import com.dataark.server.datasource.probe.ProbeProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 集中登记未绑定到具体组件的配置属性。
 *
 * <p>{@code StorageProperties} 由 SQLite 配置类启用，{@code SecretProperties} 由加解密组件启用，
 * 这里登记连接探测参数、CDC 引擎参数与切换参数（B04），保持每处 @EnableConfigurationProperties 语义清晰。
 * 统一登录（SSO）的配置也登记在这里。
 */
@Configuration
@EnableConfigurationProperties({ProbeProperties.class, EngineProperties.class,
        SwitchoverProperties.class, RepairProperties.class, SsoProperties.class})
public class PropertiesConfig {
}
