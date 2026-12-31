package com.dataark.server.engine.cluster;

import java.nio.file.Path;

/**
 * 创建一个专属集群所需的全部参数（平台按任务版本 + 准入结果算好后传入）。
 *
 * <p>为什么把端口/目录也算进来：这些是"容量与回收"的一部分，
 * 由服务层统一分配并持久化，创建器只负责按规格拉起进程 ——
 * 换一个创建器（容器/k8s）时不用改容量与回收逻辑。
 *
 * @param clusterId    集群实例 ID（同时是状态目录名）
 * @param taskId       绑定的任务
 * @param taskVersion  绑定的**不可变版本**：版本不同即视为不同集群（重启/升级必须换实例）
 * @param runId        本次运行（用于"作业停了就回收"）
 * @param slots        该集群的 TaskManager slot 数（= 任务并行度）
 * @param jmMemoryMb   JobManager 进程内存上限
 * @param tmMemoryMb   TaskManager 进程内存上限
 * @param jmMetaspaceMb JM Metaspace 上限（S1 的关键隔离项）
 * @param tmMetaspaceMb TM Metaspace 上限
 * @param restPort     REST 端口（仅绑 127.0.0.1）
 * @param rpcPort      JobManager RPC 端口（仅绑 127.0.0.1）
 * @param baseDir      本实例状态目录（conf/log/pid，销毁时保留日志、清理其余）
 * @param checkpointDir checkpoint 目录（file:// 形式，销毁不删，便于重启恢复）
 * @param savepointDir  全局保存点目录（与共享集群一致，恢复才能跨集群）
 * @param checkpointsRetained 本集群保留的 checkpoint 数；0 表示沿用 Flink 默认
 * @param cdcConnectorsInLib 是否把 CDC pipeline connector / JDBC 驱动放进该集群的 lib。
 *                          仅 Flink SQL Client 需要；CDC 任务不能放，否则 Flink 默认的
 *                          {@code org.apache.flink.} 父子优先加载会让 connector 类从系统类路径
 *                          抢先加载，缺少 {@code flink-cdc-dist} 中的接口、或造成 DorisOptions
 *                          类身份分裂。CDC 任务由 CLI 把完整 user JAR 随作业上传。
 */
public record ClusterSpec(
        String clusterId,
        String taskId,
        int taskVersion,
        String runId,
        int slots,
        int jmMemoryMb,
        int tmMemoryMb,
        int jmMetaspaceMb,
        int tmMetaspaceMb,
        int restPort,
        int rpcPort,
        Path baseDir,
        String checkpointDir,
        String savepointDir,
        int checkpointsRetained,
        boolean cdcConnectorsInLib) {

    public ClusterSpec {
        if (checkpointsRetained < 0) {
            throw new IllegalArgumentException("checkpoint 保留数不能为负数");
        }
    }

    /** 兼容既有调用方：不额外覆盖 checkpoint 保留数。 */
    public ClusterSpec(String clusterId, String taskId, int taskVersion, String runId, int slots,
                       int jmMemoryMb, int tmMemoryMb, int jmMetaspaceMb, int tmMetaspaceMb,
                       int restPort, int rpcPort, Path baseDir, String checkpointDir,
                       String savepointDir) {
        this(clusterId, taskId, taskVersion, runId, slots, jmMemoryMb, tmMemoryMb,
                jmMetaspaceMb, tmMetaspaceMb, restPort, rpcPort, baseDir, checkpointDir,
                savepointDir, 0, false);
    }

    /** 兼容既有调用方：不把 CDC connector 放进集群 lib（CDC 任务的正确口径）。 */
    public ClusterSpec(String clusterId, String taskId, int taskVersion, String runId, int slots,
                       int jmMemoryMb, int tmMemoryMb, int jmMetaspaceMb, int tmMetaspaceMb,
                       int restPort, int rpcPort, Path baseDir, String checkpointDir,
                       String savepointDir, int checkpointsRetained) {
        this(clusterId, taskId, taskVersion, runId, slots, jmMemoryMb, tmMemoryMb,
                jmMetaspaceMb, tmMetaspaceMb, restPort, rpcPort, baseDir, checkpointDir,
                savepointDir, checkpointsRetained, false);
    }

    public ClusterEndpoint endpoint() {
        return new ClusterEndpoint("http://127.0.0.1:" + restPort, "127.0.0.1:" + rpcPort, restPort);
    }
}
