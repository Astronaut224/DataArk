package com.dataark.server.engine.cluster;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * 平台启动时收敛专属集群状态（S1 方案 A）。
 *
 * <p>为什么必须是 ApplicationRunner：此刻还没有任何用户请求，库里"上次进程留下的
 * 集群实例"必然全是历史数据；这时做探测/接管/回收是**确定性的**，不需要心跳或租约。
 * 这与补数作业的启动收敛（BackfillInterruptedStartup）是同一个思路。
 */
@Component
public class ClusterStartupReconciler implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(ClusterStartupReconciler.class);

    private final DedicatedClusterService clusters;

    public ClusterStartupReconciler(DedicatedClusterService clusters) {
        this.clusters = clusters;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!clusters.enabled()) {
            // 未开启时不要扫目录：避免误杀同机上别的集群目录（默认 state-dir 可能被复用）
            log.info("专属集群未开启（dataark.engine.dedicated.enabled=false），跳过启动收敛");
            return;
        }
        DedicatedClusterService.ReconcileReport report = clusters.reconcileOnStartup();
        log.info("专属集群启动收敛完成：{}", report.summary());
    }
}
