package com.dataark.server.task.flinksql;

import org.springframework.stereotype.Component;

/**
 * 删除/更新任务时的活跃运行护栏（可扩展点）。
 *
 * <p>R3-T02 尚无 {@code flink_sql_run} 表，这里明确返回「没有活跃运行」；
 * R3-T03 引入运行表后在此查询 SUBMITTING / RUNNING / STOPPING 等活跃态，
 * 调用方（任务服务）无需改动。护栏故意放在独立组件，避免本票伪造运行态。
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
}
