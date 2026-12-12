package com.dataark.server.config;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * CDC 引擎配置（Flink CDC CLI + Flink REST）。
 *
 * <p>全部为空时视为「引擎未配置」：任务可以保存与试校验，但提交会被明确拒绝
 * （返回 409 + 提示），而不是假装成功。
 *
 * @param flinkCdcHome        Flink CDC 解压目录（其 bin/flink-cdc.sh 用于提交）
 * @param flinkHome           Flink 安装目录（传给 --flink-home）
 * @param flinkRestUrl        Flink REST 基地址，如 http://127.0.0.1:8081
 * @param jars                随作业分发的 jar（如 mysql-connector-j），会展开为多个 --jar
 * @param clientOptions       额外的 CLI 参数（如 -Drest.address=... -Djobmanager.rpc.address=...）
 * @param submitTimeoutSeconds 提交命令超时（秒）
 * @param savepointDirectory  优雅停止时 Flink 保存点目录；**drain=true 时 Flink 要求提供**，
 *                            缺失会被 Flink 以 HTTP 400 拒绝（T006 端到端实测）。
 *                            B14 起支持 hdfs://、s3:// 等，落盘位置由 Flink 侧插件负责
 * @param savepointWaitSeconds 停止时等待保存点完成的最长秒数（默认 15）。
 *                            超时不判失败而是标记"仍在生成"，由巡检/refresh 继续解析
 * @param minFreeMemoryMb      准入要求的最小内存余量（MiB，B16；0 表示不按内存限制）
 * @param queueTimeoutSeconds  排队超时秒数（B16；超时标记失败，0 表示不超时）
 * @param statusPollSeconds    运行状态巡检间隔（默认 30s，B18）
 * @param statusPollEnabled    是否启用状态巡检（默认 true）；关闭后只能手动刷新
 * @param queueEnabled        集群 slot 不足时是否排队等待（false 则直接拒绝，明确报错）
 * @param queueIntervalSeconds 排队推进的巡检间隔（秒）
 * @param slotBudget          平台可用 slot 上限；null 表示用集群实际可用量。
 *                            多团队共用集群时用它给平台留出边界
 * @param maxParallelismPerTask 单任务并行度上限（提交前校验，防止一个任务吃满集群）
 * @param sourceTimeZone      源库服务器时区（如 {@code Asia/Shanghai}、{@code GMT+08:00}）。
 *                            留空表示**提交时从源库探测**；显式配置则不再探测。
 *                            必须与 MySQL 服务器一致：Debezium 会强校验，不一致时作业
 *                            启动即失败并无限重启（现场 2026-12-03 事故根因）
 * @param checkpointInterval  作业级 checkpoint 间隔（如 {@code 30s}）。**默认 30s，空值/0 表示不注入**。
 *                            <p>为什么必须有：Flink CDC 3.7 的 MySQL 快照分配器在**并行度 > 1** 时
 *                            必须等到一次**完整 checkpoint** 才把分配器置为 finished，
 *                            之后才产出 binlog split；没有 checkpoint 就永远停在
 *                            {@code INITIAL_ASSIGNING}，表现为"快照正常、增量一条不到、作业仍 RUNNING"
 *                            （2026-12-12 反汇编 + JM 日志双向确认）。因此并行度 > 1 的可用性依赖它
 * @param checkpointStorage   checkpoint 落盘目录（如 {@code file:///data/checkpoints}）。
 *                            留空表示用 Flink 默认（JobManager 内存）——够用于"快照→增量交接"，
 *                            但 JobManager 重启后历史 checkpoint 不可用，故障恢复仍走 binlog 回放
 * @param checkpointsToRetain 保留的 checkpoint 数量（默认 3）
 */
@ConfigurationProperties(prefix = "dataark.engine")
public record EngineProperties(
        String flinkCdcHome,
        String flinkHome,
        String flinkRestUrl,
        List<String> jars,
        List<String> clientOptions,
        Integer submitTimeoutSeconds,
        String savepointDirectory,
        Integer savepointWaitSeconds,
        Integer minFreeMemoryMb,
        Integer queueTimeoutSeconds,
        Integer statusPollSeconds,
        Boolean statusPollEnabled,
        Boolean queueEnabled,
        Integer queueIntervalSeconds,
        Integer slotBudget,
        Integer maxParallelismPerTask,
        String sourceTimeZone,
        String checkpointInterval,
        String checkpointStorage,
        Integer checkpointsToRetain) {

    public EngineProperties {
        jars = jars == null ? List.of() : List.copyOf(jars);
        clientOptions = clientOptions == null ? List.of() : List.copyOf(clientOptions);
    }

    /** 三个关键路径都配置了才算可用（允许空 jars/clientOptions）。 */
    public boolean configured() {
        return notBlank(flinkCdcHome) && notBlank(flinkHome) && notBlank(flinkRestUrl);
    }

    /** 未显式关闭即启用排队（B01：单 slot 场景不应直接失败）。 */
    public boolean queueingEnabled() {
        return queueEnabled == null || queueEnabled;
    }

    public int queueInterval() {
        return queueIntervalSeconds == null || queueIntervalSeconds <= 0 ? 20 : queueIntervalSeconds;
    }

    /** 平台可用 slot 上限：显式 budget 与集群实际可用量取小（budget 为空则只看集群）。 */
    public int effectiveSlots(int clusterAvailable) {
        if (slotBudget == null || slotBudget <= 0) {
            return clusterAvailable;
        }
        return Math.min(slotBudget, clusterAvailable);
    }

    public int maxParallelism() {
        return maxParallelismPerTask == null || maxParallelismPerTask <= 0 ? 64 : maxParallelismPerTask;
    }

    /** 等待保存点完成的最长秒数；默认 15（本地/小状态足够，大状态靠 refresh 续查）。 */
    public int savepointWait() {
        return savepointWaitSeconds == null || savepointWaitSeconds <= 0 ? 15 : savepointWaitSeconds;
    }

    /** 准入要求的内存余量下限（MiB）；默认 512，0 表示不按内存限制。 */
    public long minFreeMemory() {
        return minFreeMemoryMb == null ? 512 : Math.max(0, minFreeMemoryMb);
    }

    /**
     * 排队超时秒数；默认 3600（1 小时），0 表示不超时。
     *
     * <p>默认值刻意给得宽：排队本身是正常现象（等 slot），
     * 但"等一整天"说明容量评估或调度出了问题，应该让人知道，而不是无限挂着。
     */
    public int queueTimeout() {
        return queueTimeoutSeconds == null ? 3600 : Math.max(0, queueTimeoutSeconds);
    }

    /** 状态巡检是否启用（默认启用：不启用就只能靠人点刷新，B18 的问题会复现）。 */
    public boolean statusPollingEnabled() {
        return statusPollEnabled == null || statusPollEnabled;
    }

    /** 状态巡检间隔秒数（默认 30）。 */
    public int statusPoll() {
        return statusPollSeconds == null || statusPollSeconds <= 0 ? 30 : statusPollSeconds;
    }

    public int submitTimeout() {
        return submitTimeoutSeconds == null || submitTimeoutSeconds <= 0 ? 180 : submitTimeoutSeconds;
    }

    /**
     * 显式配置的源库时区；未配置返回 {@code null}，表示提交时应去源库探测。
     *
     * <p>语义刻意区分“没配”和“配了 UTC”：前者允许平台自动发现真实时区，
     * 后者代表运维明确知道源库是 UTC，必须尊重（不再连接源库，提交更快也更确定）。
     */
    public String sourceTimeZoneOrNull() {
        return notBlank(sourceTimeZone) ? sourceTimeZone.trim() : null;
    }

    /** 预览/探测失败时使用的兜底时区：未配置按 UTC（与历史行为一致）。 */
    public String sourceTimeZoneOrDefault() {
        String configured = sourceTimeZoneOrNull();
        return configured == null ? "UTC" : configured;
    }

    /**
     * 作业级 checkpoint 间隔；**默认 30s**，显式配 {@code 0}/{@code off}/{@code none} 表示不注入。
     *
     * <p>默认开启而不是默认关闭：并行度 > 1 时若不注入 checkpoint，快照结束后
     * binlog split 永远不会被分配（静默丢增量，见类注释里的 {@code checkpointInterval} 说明）。
     * 关掉它的唯一理由是"运维在自己的 Flink 集群里已经统一配了作业级 checkpoint"。
     *
     * @return 间隔文本（如 {@code 30s}）；{@code null} 表示不注入
     */
    public String checkpointIntervalOrNull() {
        if (checkpointInterval == null) {
            return "30s";
        }
        String value = checkpointInterval.trim();
        if (value.isEmpty() || "0".equals(value) || "off".equalsIgnoreCase(value)
                || "none".equalsIgnoreCase(value)) {
            return null;
        }
        return value;
    }

    /** checkpoint 落盘目录；未配置返回 {@code null}（用 Flink 默认存储）。 */
    public String checkpointStorageOrNull() {
        return notBlank(checkpointStorage) ? checkpointStorage.trim() : null;
    }

    /** 保留 checkpoint 数；默认 3。 */
    public int checkpointsRetained() {
        return checkpointsToRetain == null || checkpointsToRetain <= 0 ? 3 : checkpointsToRetain;
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }
}
