package com.dataark.server.config;

import com.dataark.server.auth.sso.SsoProperties;
import com.dataark.server.datasource.probe.ProbeProperties;
import com.dataark.server.task.etl.EtlProperties;
import com.dataark.server.task.flinksql.FlinkSqlProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 集中登记未绑定到具体组件的配置属性。
 *
 * <p>{@code StorageProperties} 由 SQLite 配置类启用，{@code SecretProperties} 由加解密组件启用，
 * 这里登记连接探测参数、CDC 引擎参数与切换参数（B04），保持每处 @EnableConfigurationProperties 语义清晰。
 * 统一登录（SSO）与实时 ETL 的配置也登记在这里；ETL 默认关闭（{@code dataark.etl.enabled=false}），
 * 生产环境在 G 门禁通过前必须保持关闭。
 */
@Configuration
@EnableConfigurationProperties({ProbeProperties.class, EngineProperties.class,
        SwitchoverProperties.class, RepairProperties.class, SsoProperties.class,
        EtlProperties.class,
        FlinkSqlProperties.class,
        // S1 方案 A（ADR-0062）：每作业专属集群的容量与运行参数，默认关闭
        com.dataark.server.engine.cluster.DedicatedClusterProperties.class,
        // S1 安全网（不是修复）：JM Metaspace 余量不足时拒绝新提交，避免 OOM 杀掉正在跑的作业
        com.dataark.server.task.run.JmMetaspaceGuardProperties.class,
        // 并行度护栏（临时安全网）：并行度 > 1 时增量会静默丢失，默认只允许 1
        com.dataark.server.task.run.ParallelismGuardProperties.class})
public class PropertiesConfig {
}
