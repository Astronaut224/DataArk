package com.dataark.server.task.flinksql;

import java.util.List;
import org.springframework.stereotype.Component;

/**
 * 删除/更新任务时的活跃运行护栏。
 *
 * <p>活跃运行定义集中在 {@link FlinkSqlRunRepository}：SUBMITTING / RUNNING / STOPPING。
 * 删除、更新、启动和目标独占检查共用同一清单，避免各路径各自解释“活跃”。
 */
@Component
public class FlinkSqlRunGuard {

    private final FlinkSqlRunRepository runRepository;

    public FlinkSqlRunGuard(FlinkSqlRunRepository runRepository) {
        this.runRepository = runRepository;
    }

    /**
     * @return true 表示该任务存在活跃运行，删除必须被拒绝
     */
    public boolean hasActiveRun(String taskId) {
        return runRepository.findActive(taskId).isPresent();
    }

    /** 所有任务的活跃运行（含绑定的历史版本），供目标独占检查使用。 */
    public List<FlinkSqlRunRecord> activeRuns() {
        return runRepository.findActiveAll();
    }
}
