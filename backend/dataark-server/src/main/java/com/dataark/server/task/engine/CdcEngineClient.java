package com.dataark.server.task.engine;

import com.dataark.engine.flink.ClusterOverview;
import com.dataark.engine.flink.JobMetrics;
import com.dataark.engine.flink.JobStatus;
import java.nio.file.Path;

/**
 * CDC 引擎客户端：提交 pipeline、查询状态、停止/取消。
 *
 * <p>抽成接口的目的是让服务层可测：单元/集成测试注入假实现，不必真的起 Flink 集群；
 * 生产实现见 {@link CliCdcEngineClient}（提交走 CLI，状态/停止走 Flink REST）。
 */
public interface CdcEngineClient {

    /**
     * 绑定到某个集群端点的客户端视图（S1 方案 A：专属集群）。
     *
     * <p>为什么用"视图"而不是把端点参数塞进每个方法：专属集群的**提交、状态、保存点、取消**
     * 必须全部打到同一个 REST 上，逐个方法传端点很容易漏掉一处，表现为"作业查不到（404）"。
     * 默认实现返回自身——共享集群与其他实现不受影响。
     */
    default CdcEngineClient forCluster(com.dataark.server.engine.cluster.ClusterEndpoint endpoint) {
        return this;
    }

    /** 引擎是否已配置（未配置时提交必须明确失败，不能假装成功）。 */
    boolean configured();

    /**
     * 提交 pipeline YAML。
     *
     * @param pipelineFile  已写好的 YAML 文件（含明文密码，调用方负责权限与删除）
     * @param savepointPath 可选保存点路径（恢复场景）
     * @return 提交结果（Flink job id + 输出摘要）
     */
    SubmittedJob submit(Path pipelineFile, String savepointPath);

    JobStatus status(String jobId);

    /**
     * 作业异常根因（NULL/空表示拿不到）。
     *
     * <p>默认返回空：仅真实 CLI 客户端实现；测试桩与"引擎未配置"场景保持空，
     * 不会因为取不到根因而影响状态机。
     */
    default java.util.Optional<String> jobRootCause(String jobId) {
        return java.util.Optional.empty();
    }

    /**
     * 集群概览（容量判断）：{@code GET /overview}。
     *
     * <p>B01 的关键依赖：提交前用它判断 slot 是否够用，避免把作业丢给 Flink 后
     * 因 {@code NoResourceAvailableException} 直接失败。
     */
    ClusterOverview clusterOverview();

    /**
     * 作业指标（V0.3.0 运行总览的真实数据来源）。
     *
     * <p>返回 {@code null} 表示"这次没取到"（引擎未配置、作业已结束、REST 不支持），
     * 调用方必须显示"未接入"而不是 0。
     */
    JobMetrics jobMetrics(String jobId);

    /**
     * JobManager 的 Metaspace 余量（S1 专项的安全网）。
     *
     * <p>默认返回 {@link java.util.Optional#empty()}：测试桩与未配置引擎不需要实现它。
     *
     * <p><b>语义</b>：empty = 取不到（按"不评估"处理，绝不能当成充足）；
     * 有值 = 当前 JM 的已用/上限字节数。
     */
    default java.util.Optional<com.dataark.engine.flink.FlinkRestClient.MetaspaceUsage>
            jobManagerMetaspace() {
        return java.util.Optional.empty();
    }

    /**
     * 作业 checkpoint 状态（V0.3.1）：{@code GET /jobs/:id/checkpoints}。
     *
     * <p>与 {@link #jobMetrics} 的失败策略不同：这里**不吞异常**。
     * 因为调用方需要区分两种情况——
     * <ul>
     *   <li>REST 临时不可达：这一轮跳过，下轮再采；</li>
     *   <li>HTTP 404（作业已被 Flink 遗忘）：这是状态事实，必须让上层收敛，不能静默跳过。</li>
     * </ul>
     * 吞成 null 会让两种情况无法区分。
     */
    com.dataark.engine.flink.CheckpointStatus jobCheckpoints(String jobId);

    /**
     * 集群资源规格（B16）：内存/CPU 余量。
     *
     * @return 取不到时返回 {@code null} 或 {@code unknown()}，调用方应降级为只看 slot
     */
    com.dataark.engine.flink.ClusterResources clusterResources();

    /**
     * 优雅停止并尽量取回保存点路径（B14）。
     *
     * <p>返回结果而不是 void：从分布式文件系统恢复时，**必须知道 Flink 实际写出的路径**
     * （`hdfs://.../savepoint-xxx`），否则只能人工去集群侧抄。
     */
    StopResult stop(String jobId);

    /**
     * 停止结果。
     *
     * @param triggerId    本次保存点异步操作的 triggerId（后续可用它再查）
     * @param savepointPath 已成功生成的保存点路径；未完成/失败时为 null
     * @param failureReason 失败原因；成功时为 null
     * @param pending       true 表示超时仍未完成（作业在停，保存点还在写）
     */
    record StopResult(String triggerId, String savepointPath, String failureReason, boolean pending) {

        static StopResult done(String triggerId, String savepointPath) {
            return new StopResult(triggerId, savepointPath, null, false);
        }

        static StopResult failed(String triggerId, String reason) {
            return new StopResult(triggerId, null, reason, false);
        }

        static StopResult stillRunning(String triggerId) {
            return new StopResult(triggerId, null, null, true);
        }

        /** 拼进 run 消息的可读说明（不夸大：没取到路径就说没取到）。 */
        public String describe() {
            if (savepointPath != null && !savepointPath.isBlank()) {
                return "已停止，保存点：" + savepointPath;
            }
            if (failedReasonPresent()) {
                return "停止过程中保存点失败：" + failureReason;
            }
            return "已请求停止，保存点仍在生成（triggerId=" + triggerId
                    + "）；稍后刷新该运行可获取实际路径";
        }

        private boolean failedReasonPresent() {
            return failureReason != null && !failureReason.isBlank();
        }
    }

    /** 立即取消。 */
    void cancel(String jobId);

    /**
     * 查询一次保存点异步操作的结果（B18：停止时没等到就由巡检续查）。
     *
     * @return 结果；引擎未配置时返回 null（巡检调用不该因此抛异常）
     */
    com.dataark.engine.flink.FlinkRestClient.SavepointOperation savepointOperation(
            String jobId, String triggerId);

    /**
     * 删除一个保存点（B03）：{@code POST /savepoint-disposal}。
     *
     * @return 删除操作 triggerId；引擎未配置时抛异常（删除必须有真实执行者，不能假装成功）
     */
    String disposeSavepoint(String savepointPath, String triggerId);

    /** 查询保存点删除结果；引擎未配置时返回 null。 */
    com.dataark.engine.flink.FlinkRestClient.SavepointOperation disposalOperation(String triggerId);

    /**
     * 提交结果。
     *
     * @param outputTail 已脱敏的输出尾部（便于排障，不含密码）
     */
    record SubmittedJob(String jobId, String outputTail) {
    }
}
