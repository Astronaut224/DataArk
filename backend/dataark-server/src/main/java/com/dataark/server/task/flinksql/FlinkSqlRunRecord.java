package com.dataark.server.task.flinksql;

import com.dataark.server.engine.cluster.ClusterEndpoint;
import java.time.Instant;

/**
 * 一次 Flink SQL 运行记录（对应 {@code flink_sql_run}）。
 *
 * <p>只保存脱敏 message、jobId 与专属端点；不含 SQL、口令或完整连接串。
 */
public record FlinkSqlRunRecord(
        String id,
        String taskId,
        int taskVersion,
        String jobId,
        String jobName,
        FlinkSqlRunStatus status,
        String trigger,
        int parallelism,
        String message,
        String flinkState,
        String clusterId,
        String clusterRestUrl,
        String clusterRpcAddress,
        Integer clusterRestPort,
        String createdBy,
        Instant createdAt,
        Instant startedAt,
        Instant endedAt,
        Instant stopRequestedAt,
        Instant updatedAt) {

    public ClusterEndpoint endpoint() {
        if (clusterRestUrl == null || clusterRestUrl.isBlank()) {
            return null;
        }
        return new ClusterEndpoint(clusterRestUrl, clusterRpcAddress, clusterRestPort == null ? 0 : clusterRestPort);
    }

    public FlinkSqlRunRecord withCluster(String clusterId, ClusterEndpoint endpoint) {
        return new FlinkSqlRunRecord(id, taskId, taskVersion, jobId, jobName, status, trigger,
                parallelism, message, flinkState, clusterId, endpoint.restUrl(),
                endpoint.rpcAddress(), endpoint.restPort(), createdBy, createdAt, startedAt,
                endedAt, stopRequestedAt, updatedAt);
    }

    /**
     * 复制并替换字段；null 表示保持不变（时间字段需要显式传入）。
     */
    public FlinkSqlRunRecord copy(String jobId, FlinkSqlRunStatus newStatus, String message,
                                  String flinkState, Instant startedAt, Instant endedAt,
                                  Instant updatedAt) {
        return new FlinkSqlRunRecord(id, taskId, taskVersion,
                jobId == null ? this.jobId : jobId,
                jobName,
                newStatus == null ? status : newStatus,
                trigger, parallelism,
                message == null ? this.message : message,
                flinkState == null ? this.flinkState : flinkState,
                clusterId, clusterRestUrl, clusterRpcAddress, clusterRestPort, createdBy,
                createdAt,
                startedAt == null ? this.startedAt : startedAt,
                endedAt == null ? this.endedAt : endedAt,
                stopRequestedAt,
                updatedAt == null ? Instant.now() : updatedAt);
    }

    /** 停止请求时间由生命周期显式写入；copy 不改变它，避免无关状态刷新重置超时起点。 */
    public FlinkSqlRunRecord withStopRequestedAt(Instant stopRequestedAt, Instant updatedAt) {
        return new FlinkSqlRunRecord(id, taskId, taskVersion, jobId, jobName, status, trigger,
                parallelism, message, flinkState, clusterId, clusterRestUrl, clusterRpcAddress,
                clusterRestPort, createdBy, createdAt, startedAt, endedAt, stopRequestedAt,
                updatedAt == null ? Instant.now() : updatedAt);
    }
}
