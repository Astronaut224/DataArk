package com.dataark.server.engine.cluster;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 专属集群的 TaskManager 进程看护。
 *
 * <p>为什么必须由平台巡检：Flink 的 restart-strategy 只能重启作业，不能把已经消失的
 * TaskManager JVM 拉回来；没有看护时 TM 丢失一次，作业会耗尽重试后永久失败。
 * 巡检只处理 RUNNING 实例，且重启与释放共用集群生命周期锁，避免释放后又被拉起。
 */
@Component
public class DedicatedClusterSupervisor {

    private static final Logger log = LoggerFactory.getLogger(DedicatedClusterSupervisor.class);

    private final DedicatedClusterService clusters;

    public DedicatedClusterSupervisor(DedicatedClusterService clusters) {
        this.clusters = clusters;
    }

    @Scheduled(
            fixedDelayString = "${dataark.engine.dedicated.supervisor-interval-seconds:10}000",
            initialDelayString = "${dataark.engine.dedicated.supervisor-initial-delay-seconds:10}000")
    public void supervise() {
        try {
            DedicatedClusterService.SuperviseReport report = clusters.superviseTaskManagers();
            if (report != null && (report.restarted() > 0 || report.failed() > 0)) {
                log.warn("专属集群 TaskManager 巡检：{}", report.summary());
            }
        } catch (RuntimeException e) {
            // 调度器不能因单次异常停摆：实例仍在库中，下一轮会继续巡检
            log.warn("专属集群 TaskManager 巡检失败，将在下一轮重试：{}", e.getMessage());
        }
    }
}
