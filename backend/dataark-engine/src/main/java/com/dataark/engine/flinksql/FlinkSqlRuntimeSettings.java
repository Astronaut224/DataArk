package com.dataark.engine.flinksql;

import java.util.ArrayList;
import java.util.List;

/**
 * 一次 Flink SQL 运行的运行时设置。
 *
 * <p>作业名、并行度、checkpoint 间隔/模式由 SQL 执行计划统一生成；checkpoint 保留数是
 * Flink 1.20.1 的集群级配置（{@code execution.checkpointing.num-retained}），SQL
 * {@code SET} 不会改变它，因此由调用方交给专属集群配置生成器。这里仍把保留数放在同一个
 * 值对象里，避免两个模块各自读取引擎设置。
 *
 * <p>预览使用占位作业名；提交使用真实作业名。该值对象不包含凭据。
 */
public record FlinkSqlRuntimeSettings(
        String jobName,
        String checkpointInterval,
        String checkpointMode,
        int checkpointsRetained,
        int parallelism) {

    public static final String PREVIEW_JOB_NAME = "dataark-flink-sql-preview";
    public static final String EXACTLY_ONCE = "EXACTLY_ONCE";

    public FlinkSqlRuntimeSettings {
        if (jobName == null || jobName.isBlank()) {
            throw new IllegalArgumentException("Flink SQL 作业名不能为空");
        }
        jobName = jobName.trim();
        if (parallelism != 1) {
            throw new IllegalArgumentException("Flink SQL 首期并行度固定为 1");
        }
        if (checkpointsRetained < 1) {
            throw new IllegalArgumentException("checkpoint 保留数必须大于等于 1");
        }
        checkpointInterval = checkpointInterval == null || checkpointInterval.isBlank()
                ? null : checkpointInterval.trim();
        checkpointMode = checkpointMode == null || checkpointMode.isBlank()
                ? EXACTLY_ONCE : checkpointMode.trim();
    }

    /** 单元测试/默认预览：占位作业名、默认 checkpoint 设置。 */
    public static FlinkSqlRuntimeSettings preview() {
        return preview("30s", 3);
    }

    /** 服务端预览：使用当前引擎设置，但作业名是占位值。 */
    public static FlinkSqlRuntimeSettings preview(String checkpointInterval, int checkpointsRetained) {
        return new FlinkSqlRuntimeSettings(PREVIEW_JOB_NAME, checkpointInterval, EXACTLY_ONCE,
                checkpointsRetained, 1);
    }

    /** SQL 级运行时 SET；保留数不在此列，由专属集群配置应用。 */
    public List<String> setStatements() {
        List<String> statements = new ArrayList<>();
        statements.add("SET 'pipeline.name' = '" + sqlLiteral(jobName) + "'");
        statements.add("SET 'parallelism.default' = '" + parallelism + "'");
        if (checkpointInterval != null) {
            statements.add("SET 'execution.checkpointing.interval' = '"
                    + sqlLiteral(checkpointInterval) + "'");
            statements.add("SET 'execution.checkpointing.mode' = '"
                    + sqlLiteral(checkpointMode) + "'");
        }
        return List.copyOf(statements);
    }

    /** 预览/提交脚本里的说明行：保留数实际由专属集群配置应用。 */
    public String clusterConfigComment() {
        return "-- 专属集群配置：execution.checkpointing.num-retained = " + checkpointsRetained;
    }

    private static String sqlLiteral(String value) {
        return value.replace("'", "''");
    }
}
