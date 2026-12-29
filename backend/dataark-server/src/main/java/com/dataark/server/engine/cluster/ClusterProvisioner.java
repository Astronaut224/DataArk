package com.dataark.server.engine.cluster;

/**
 * 专属集群的创建/销毁 SPI。
 *
 * <p>为什么抽接口：本仓库当前形态（Docker Compose / 单机 tar 包）用**进程**拉起
 * 一套 standalone Flink 就够了，不需要 k8s；但生产形态可能换成容器或 k8s。
 * 把"起停"与"容量/回收/状态机"分开，将来加一个容器实现即可，
 * 不需要动准入门禁与恢复逻辑（也避免现在为了 k8s 做无必要的重构）。
 *
 * <p>实现约定：
 * <ul>
 *   <li>{@link #start} 必须**阻塞到集群可用**（REST 能答且 TM 已注册），
 *       否则上层会把"还没起来"当成"提交成功"；</li>
 *   <li>{@link #stop} 必须做到**进程真的没了**（含强制终止），
 *       不能只发信号就返回 —— 孤儿进程会一直吃内存；</li>
 *   <li>实现不得吞异常：起不来就是起不来，让上层把实例标成 FAILED 并保留日志。</li>
 * </ul>
 */
public interface ClusterProvisioner {

    /**
     * 拉起一套专属集群并等到可用。
     *
     * @throws ClusterProvisionException 启动失败（超时、端口占用、进程立即退出等）
     */
    StartedCluster start(ClusterSpec spec);

    /** 停止并回收进程；幂等（进程已经不在也算成功）。 */
    void stop(StartedCluster cluster, int graceSeconds);

    /**
     * 仅重启 TaskManager（JobManager 仍在运行时），并阻塞到新 TM 注册且有可用的 slot。
     *
     * <p>失败时必须清理本次拉起的半成品 TM，避免巡检每次重试都泄漏 JVM。
     */
    long restartTaskManager(ClusterSpec spec);

    /** 探测端点是否可用（REST /overview 能答）。取不到指标不算健康。 */
    boolean healthy(ClusterEndpoint endpoint);

    /** 创建成功后的句柄：进程号 + 端点。 */
    record StartedCluster(String clusterId, ClusterEndpoint endpoint, long jmPid, long tmPid) {
    }

    /** 集群创建失败（带可读原因，便于直接写进实例记录与界面）。 */
    class ClusterProvisionException extends RuntimeException {
        public ClusterProvisionException(String message) {
            super(message);
        }

        public ClusterProvisionException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
