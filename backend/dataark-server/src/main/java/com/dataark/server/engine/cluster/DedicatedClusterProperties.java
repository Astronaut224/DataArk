package com.dataark.server.engine.cluster;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 专属集群（S1 方案 A）的容量与运行参数。
 *
 * <p>默认**关闭**（{@code enabled=false}）：未显式开启时提交流程与历史完全一致，
 * 不会因为引了这套代码而改变任何现有任务的行为。
 *
 * <p>参数都有保守默认值，目的是"开了就有一组能跑的边界"，而不是让人先猜数字：
 * 每作业 1 GiB JM + 1 GiB TM（实测一套空载集群约 500MB RSS）；
 * 最多 4 套 / 8 GiB 合计（准入按**配置上限**算，不按 RSS —— 配置是确定值，RSS 会随 GC 波动）。
 *
 * @param enabled            是否允许任务选择专属执行模式
 * @param maxClusters        同时存在的专属集群上限（含 PROVISIONING）
 * @param memoryBudgetMb     专属集群合计内存上限（JM+TM 配置值之和）
 * @param jmMemoryMb         单集群 JM 进程内存
 * @param tmMemoryMb         单集群 TM 进程内存
 * @param jmMetaspaceMb      单集群 JM Metaspace 上限（S1 的隔离对象）
 * @param tmMetaspaceMb      单集群 TM Metaspace 上限
 * @param restPortStart      REST 端口分配起点（含）
 * @param restPortEnd        REST 端口分配终点（不含）
 * @param rpcPortStart       RPC 端口分配起点（含）
 * @param rpcPortEnd         RPC 端口分配终点（不含）
 * @param startTimeoutSeconds 起 JM/TM 并等待可用的超时
 * @param stopGraceSeconds   停止时优雅等待秒数，超时强制终止
 * @param logRetentionDays   销毁后日志保留天数（诊断信息必须留得住）
 * @param stateDir           集群状态根目录（conf/log/checkpoint 都在这下面）
 */
@ConfigurationProperties(prefix = "dataark.engine.dedicated")
public record DedicatedClusterProperties(
        Boolean enabled,
        Integer maxClusters,
        Integer memoryBudgetMb,
        Integer jmMemoryMb,
        Integer tmMemoryMb,
        Integer jmMetaspaceMb,
        Integer tmMetaspaceMb,
        Integer restPortStart,
        Integer restPortEnd,
        Integer rpcPortStart,
        Integer rpcPortEnd,
        Integer startTimeoutSeconds,
        Integer stopGraceSeconds,
        Integer logRetentionDays,
        String stateDir) {

    public DedicatedClusterProperties {
        enabled = enabled != null && enabled;
        maxClusters = positive(maxClusters, 4);
        memoryBudgetMb = positive(memoryBudgetMb, 8192);
        jmMemoryMb = positive(jmMemoryMb, 1024);
        tmMemoryMb = positive(tmMemoryMb, 1024);
        jmMetaspaceMb = positive(jmMetaspaceMb, 512);
        tmMetaspaceMb = positive(tmMetaspaceMb, 512);
        restPortStart = positive(restPortStart, 18500);
        restPortEnd = positive(restPortEnd, restPortStart + 100);
        rpcPortStart = positive(rpcPortStart, 19000);
        rpcPortEnd = positive(rpcPortEnd, rpcPortStart + 100);
        startTimeoutSeconds = positive(startTimeoutSeconds, 120);
        stopGraceSeconds = positive(stopGraceSeconds, 15);
        logRetentionDays = positive(logRetentionDays, 7);
        stateDir = stateDir == null || stateDir.isBlank() ? "./data/clusters" : stateDir.trim();
    }

    /** 单套集群占用的配置内存。 */
    public int clusterMemoryMb() {
        return jmMemoryMb + tmMemoryMb;
    }

    /** 当前预算下最多还能开几套（受 maxClusters 与内存预算双重限制）。 */
    public int capacityByMemory() {
        return Math.max(0, memoryBudgetMb / Math.max(1, clusterMemoryMb()));
    }

    public int effectiveMaxClusters() {
        return Math.min(maxClusters, capacityByMemory());
    }

    public int restPortCount() {
        return Math.max(1, restPortEnd - restPortStart);
    }

    public int rpcPortCount() {
        return Math.max(1, rpcPortEnd - rpcPortStart);
    }

    private static Integer positive(Integer value, int fallback) {
        return value == null || value <= 0 ? fallback : value;
    }
}
