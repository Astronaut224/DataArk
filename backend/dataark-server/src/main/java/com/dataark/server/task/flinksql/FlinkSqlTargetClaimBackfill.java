package com.dataark.server.task.flinksql;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * 启动时保守回填 Flink SQL 目标声明。
 *
 * <p>只读取任务当前版本与活跃运行绑定版本，不自动解决历史多写入者冲突；回填失败不阻塞启动，
 * 由 {@link FlinkSqlRunStatusScheduler} 每轮全量重算继续重试。
 */
@Component
public class FlinkSqlTargetClaimBackfill implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(FlinkSqlTargetClaimBackfill.class);

    private final FlinkSqlTargetClaimService targetClaims;

    public FlinkSqlTargetClaimBackfill(FlinkSqlTargetClaimService targetClaims) {
        this.targetClaims = targetClaims;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            int changes = targetClaims.reconcileAll();
            if (changes > 0) {
                log.info("Flink SQL 目标声明启动回填完成：{} 行变化", changes);
            }
        } catch (RuntimeException e) {
            log.warn("Flink SQL 目标声明启动回填失败，将由后台巡检重试：{}", e.getMessage());
        }
    }
}
