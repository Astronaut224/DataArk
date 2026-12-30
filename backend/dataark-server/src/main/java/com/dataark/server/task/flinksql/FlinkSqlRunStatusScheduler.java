package com.dataark.server.task.flinksql;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Flink SQL 运行状态巡检。
 *
 * <p>和 CDC 的 RunStatusScheduler 一样用轮询而不是事件：Flink 侧结束信号没有可靠回调，
 * 轮询能在平台重启后自愈。沿用现有状态巡检总开关与间隔，不新增功能开关；功能开关关闭时
 * 已有运行仍然必须收敛，因此这里不读取 Flink SQL 功能开关。
 */
@Component
@Profile("!test")
public class FlinkSqlRunStatusScheduler {

    private static final Logger log = LoggerFactory.getLogger(FlinkSqlRunStatusScheduler.class);

    private final FlinkSqlRunLifecycle lifecycle;
    private final FlinkSqlTargetClaimService targetClaims;
    private final boolean statusPollingEnabled;

    public FlinkSqlRunStatusScheduler(
            FlinkSqlRunLifecycle lifecycle,
            FlinkSqlTargetClaimService targetClaims,
            @Value("${dataark.engine.status-poll-enabled:true}") boolean statusPollingEnabled) {
        this.lifecycle = lifecycle;
        this.targetClaims = targetClaims;
        this.statusPollingEnabled = statusPollingEnabled;
    }

    @Scheduled(fixedDelayString = "${dataark.engine.status-interval-seconds:30}000")
    public void tick() {
        if (!statusPollingEnabled) {
            return;
        }
        try {
            int changed = lifecycle.reconcileActiveRuns();
            if (changed > 0) {
                log.info("Flink SQL 状态巡检：本轮有 {} 个运行状态发生变化", changed);
            }
        } catch (RuntimeException e) {
            // 单轮失败不能让调度停摆；活跃运行仍在库中，下一轮继续。
            log.warn("Flink SQL 状态巡检失败，将在下一轮重试：{}", e.getMessage());
        }
        try {
            targetClaims.reconcileAll();
        } catch (RuntimeException e) {
            // 声明释放/回填失败同样不能停摆；下一轮全量重算继续。
            log.warn("Flink SQL 目标声明巡检失败，将在下一轮重试：{}", e.getMessage());
        }
    }
}
