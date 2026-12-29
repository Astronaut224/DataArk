package com.dataark.server.task.flinksql;

import com.dataark.engine.flink.JobStatus;
import com.dataark.server.engine.cluster.ClusterEndpoint;
import java.nio.file.Path;
import java.util.Optional;

/**
 * Flink SQL 运行器端口（独立于 CDC 的 {@code CdcEngineClient}）。
 *
 * <p>提交：SQL Client 写临时文件并提交到专属集群；状态/取消：同一专属集群 REST。
 * 服务端用 Fake 实现覆盖生命周期；真实实现是 {@link SqlClientFlinkSqlJobRunner}。
 */
public interface FlinkSqlJobRunner {

    /** 配置预检；缺失时抛 409 + FLINK_SQL_ENGINE_NOT_CONFIGURED，不得假装可提交。 */
    void requireReady();

    /**
     * @param sqlText     含真实凭据的完整 SQL（调用方不得记录；实现负责写 0600 临时文件并清理）
     * @param jobName     可追踪的作业名
     * @param endpoint    本次运行专属集群端点
     * @param flinkLibDir 该专属集群的 lib（Flink lib + mysql/doris connector + mysql-connector-j）
     */
    SubmittedJob submit(String sqlText, String jobName, ClusterEndpoint endpoint, Path flinkLibDir);

    JobStatus status(String jobId, ClusterEndpoint endpoint);

    void cancel(String jobId, ClusterEndpoint endpoint);

    Optional<String> rootCause(String jobId, ClusterEndpoint endpoint);

    /** 提交结果；outputTail 必须已脱敏。 */
    record SubmittedJob(String jobId, String outputTail) {
    }
}
