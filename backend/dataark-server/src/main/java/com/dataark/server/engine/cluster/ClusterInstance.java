package com.dataark.server.engine.cluster;

import java.time.Instant;

/**
 * 专属集群实例的持久化视图（对应表 {@code engine_cluster_instance}）。
 *
 * <p>为什么要落库而不是只放内存：平台重启后必须能回答"我有几个集群、它们还在不在、
 * 绑的是哪个任务版本"——否则要么重复创建（资源泄漏），要么把孤儿进程当成不存在。
 *
 * @param jmPid / tmPid 进程号；平台重启后用它判断"还活着"并接管/回收
 * @param lastError     最近一次失败原因（创建失败、探测失败），供界面与排障使用
 */
public record ClusterInstance(
        String id,
        String taskId,
        int taskVersion,
        String runId,
        ClusterStatus status,
        String restUrl,
        int restPort,
        int rpcPort,
        long jmPid,
        long tmPid,
        String stateDir,
        int jmMemoryMb,
        int tmMemoryMb,
        int slots,
        String lastError,
        Instant createdAt,
        Instant updatedAt) {

    public ClusterEndpoint endpoint() {
        return new ClusterEndpoint(restUrl, "127.0.0.1:" + rpcPort, restPort);
    }

    /** 本实例合计占用内存（JM + TM 进程上限），容量准入按这个数算，不按 RSS 猜。 */
    public int memoryMb() {
        return jmMemoryMb + tmMemoryMb;
    }

    public ClusterInstance with(ClusterStatus newStatus, String error, Instant now) {
        return new ClusterInstance(id, taskId, taskVersion, runId, newStatus, restUrl, restPort,
                rpcPort, jmPid, tmPid, stateDir, jmMemoryMb, tmMemoryMb, slots, error,
                createdAt, now);
    }

    /** TM 被自动重启后只替换 PID 与最近错误，JM/端口/目录保持不变。 */
    public ClusterInstance withTaskManager(long newTmPid, String error, Instant now) {
        return new ClusterInstance(id, taskId, taskVersion, runId, status, restUrl, restPort,
                rpcPort, jmPid, newTmPid, stateDir, jmMemoryMb, tmMemoryMb, slots, error,
                createdAt, now);
    }
}
