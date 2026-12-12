package com.dataark.server.task.engine;

import com.dataark.engine.flink.ClusterOverview;
import com.dataark.engine.flink.EngineException;
import com.dataark.engine.flink.FlinkRestClient;
import com.dataark.engine.flink.JobStatus;
import com.dataark.engine.pipeline.FlinkCdcCli;
import com.dataark.server.config.EngineProperties;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 生产实现：提交走 Flink CDC CLI，状态/停止走 Flink REST。
 *
 * <p>关键约束（来自 T004 真实集群验证，见 ADR-0007）：
 * <ul>
 *   <li>CDC 3.7 CLI **没有 {@code -f}**，pipeline 文件是位置参数；</li>
 *   <li>远端提交需要 {@code --flink-home} 与 {@code -t remote}；</li>
 *   <li>MySQL JDBC 驱动等必须以 {@code --jar} 随作业分发；</li>
 *   <li>集群寻址用 {@code -Djobmanager.rpc.address/-Drest.address} 显式指定；</li>
 *   <li>优雅停止是 <b>POST</b> {@code /jobs/{id}/stop}，{@code ?mode=stop} 在 1.20 已移除。</li>
 * </ul>
 */
@Component
public class CliCdcEngineClient implements CdcEngineClient {

    private static final Logger log = LoggerFactory.getLogger(CliCdcEngineClient.class);
    private static final Pattern JOB_ID = Pattern.compile("Job ID:\\s*([0-9a-f]{32})");
    private static final int OUTPUT_TAIL = 3000;

    private final EngineProperties properties;
    private final FlinkRestClient restClient;
    /** 专属集群的客户端参数覆盖（共享集群为空）：REST/RPC 地址与端口必须**整体替换**，不能叠加。 */
    private final java.util.List<String> clusterOverrides;

    /**
     * 注入用构造器：显式标注 {@code @Autowired}。
     *
     * <p>本类有两个构造器（共享集群 / 专属集群视图），不标注会让 Spring 选不出注入构造器
     * ——这正是仓库门禁 {@code check-spring-constructors.sh} 拦的那个坑（已两次导致上下文启动失败）。
     */
    @org.springframework.beans.factory.annotation.Autowired
    public CliCdcEngineClient(EngineProperties properties) {
        this(properties, properties.configured() ? properties.flinkRestUrl() : null, java.util.List.of());
    }

    private CliCdcEngineClient(EngineProperties properties, String restUrl,
                               java.util.List<String> clusterOverrides) {
        this.properties = properties;
        this.restClient = restUrl == null || restUrl.isBlank() ? null : new FlinkRestClient(restUrl);
        this.clusterOverrides = java.util.List.copyOf(clusterOverrides);
    }

    /**
     * S1 方案 A：返回绑定到专属集群的客户端视图。
     *
     * <p>这里**整体替换** rest/rpc 参数（并把配置里的同类 -D 过滤掉）：
     * 若只追加，CLI 会用到共享集群的地址，作业会被提交到错误的集群上，
     * 排查时表现为"提交成功但共享集群里出现了一个本不该存在的作业"。
     */
    @Override
    public CdcEngineClient forCluster(com.dataark.server.engine.cluster.ClusterEndpoint endpoint) {
        if (endpoint == null) {
            return this;
        }
        String host = endpoint.rpcAddress();
        if (host != null && host.contains(":")) {
            host = host.substring(0, host.lastIndexOf(':'));
        }
        // 定期 checkpoint 只能在这里开，**写在集群 flink-conf 里对 CDC 作业无效**：
        // 2026-12-12 实测，CDC 3.x 会给作业设置 interval=Long.MAX_VALUE（等于不检查点），
        // 且 pipeline YAML 里写 `pipeline.execution.checkpointing.interval` 也不被采纳
        // （生效配置仍是 MAX_VALUE）。真正生效的是作业级 `-D`：
        // 同样参数经 `-D` 传入后，/jobs/:id/checkpoints/config 变成
        // {"mode":"exactly_once","interval":10000}（已验证）。
        //
        // 只对**专属集群**加：共享集群是既有生产路径，行为保持不变（零回归），
        // 需要时由部署方在 DATAARK_ENGINE_CLIENT_OPTIONS 里显式开启。
        // 定期 checkpoint **不在这里加**：并行度 > 1 的增量能否启动就取决于它（见
        // buildCommand 里的 checkpointOptions），因此它对**所有**集群都必须生效，
        // 包括共享集群。这里只负责把地址/端口整体替换掉。
        java.util.List<String> overrides = java.util.List.of(
                "-Drest.address=" + host,
                "-Drest.port=" + endpoint.restPort(),
                "-Djobmanager.rpc.address=" + host);
        return new CliCdcEngineClient(properties, endpoint.restUrl(), overrides);
    }

    @Override
    public boolean configured() {
        return properties.configured();
    }

    @Override
    public SubmittedJob submit(Path pipelineFile, String savepointPath) {
        requireConfigured();
        List<String> command = buildCommand(properties, pipelineFile, savepointPath, clusterOverrides);

        ProcessResult result = run(command);
        if (result.exitCode() != 0) {
            throw new EngineException("提交失败（退出码 " + result.exitCode() + "）：" + tail(result.output()));
        }
        String jobId = parseJobId(result.output());
        log.info("pipeline 已提交：jobId={} file={}", jobId, pipelineFile.getFileName());
        return new SubmittedJob(jobId, tail(result.output()));
    }

    @Override
    public java.util.Optional<FlinkRestClient.MetaspaceUsage> jobManagerMetaspace() {
        if (restClient == null) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.ofNullable(restClient.jobManagerMetaspace());
    }

    @Override
    public ClusterOverview clusterOverview() {
        requireConfigured();
        return restClient.clusterOverview();
    }

    /**
     * 指标采集失败返回 null 而不是抛错：总览页不该因为"某个作业的指标接口超时"整页报错。
     */
    @Override
    public com.dataark.engine.flink.JobMetrics jobMetrics(String jobId) {
        if (restClient == null) {
            return null;
        }
        try {
            return restClient.jobMetrics(jobId);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * checkpoint 状态：**不吞异常**（见接口注释）。
     * 未配置引擎时明确失败，避免调用方把"没配置"误当成"没有 checkpoint"。
     */
    @Override
    public com.dataark.engine.flink.CheckpointStatus jobCheckpoints(String jobId) {
        requireConfigured();
        return restClient.jobCheckpoints(jobId);
    }

    @Override
    public com.dataark.engine.flink.ClusterResources clusterResources() {
        if (!configured()) {
            return com.dataark.engine.flink.ClusterResources.unknown();
        }
        return restClient.clusterResources();
    }

    @Override
    public java.util.Optional<String> jobRootCause(String jobId) {
        return restClient == null ? java.util.Optional.empty() : restClient.jobRootCause(jobId);
    }

    @Override
    public JobStatus status(String jobId) {
        requireConfigured();
        return restClient.status(jobId);
    }

    /**
     * 优雅停止并取回保存点路径（B14）。
     *
     * <p>流程（依据 Flink 1.20 官方 OpenAPI）：
     * <ol>
     *   <li>校验保存点目录 scheme（写错立刻报错，不要等 Flink 在启动阶段抛 ClassNotFound）；</li>
     *   <li>生成 {@code [0-9a-f]{32}} 的 triggerId 并随 stop 请求下发 —— 自带 id 才能确定性轮询，
     *       不依赖响应里返回的 request-id（那个丢了就再也找不回这次保存点）；</li>
     *   <li>轮询 {@code GET /jobs/:id/savepoints/:triggerId} 直到 COMPLETED / 失败 / 超时。</li>
     * </ol>
     *
     * <p>超时不等于失败：作业确实在停、保存点还在写。此时返回 {@code pending}，
     * 由 refresh 继续解析——**不谎报成功，也不武断判失败**。
     */
    @Override
    public CdcEngineClient.StopResult stop(String jobId) {
        requireConfigured();
        // drain=true 时 Flink 必须知道保存点落盘位置，否则返回 HTTP 400（T006 实测）
        // 方案写错必须拦（配置错误）；可达性只记日志（Flink 可能在远程，本地看不到不代表不可用）
        String directory = SavepointPaths.validTargetDirectory(properties.savepointDirectory())
                .orElse(null);
        if (directory != null) {
            SavepointPaths.Preflight preflight = SavepointPaths.preflight(directory,
                    properties.flinkHome() == null ? null : Path.of(properties.flinkHome()));
            if (!preflight.usable()) {
                log.warn("保存点目录预检未通过（仍继续尝试停止）：{}", preflight.detail());
            }
        }

        String triggerId = newTriggerId();
        String actualTrigger = restClient.stopWithSavepoint(jobId, directory, triggerId);
        String waiting = actualTrigger == null || actualTrigger.isBlank() ? triggerId : actualTrigger;

        int waitSeconds = properties.savepointWait();
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(waitSeconds).toNanos();
        while (System.nanoTime() < deadline) {
            FlinkRestClient.SavepointOperation operation =
                    restClient.savepointOperation(jobId, waiting);
            if (operation.failed()) {
                return CdcEngineClient.StopResult.failed(waiting, operation.failureCause());
            }
            if (operation.completed()) {
                String location = operation.location();
                if (location == null || location.isBlank()) {
                    return locationMissing(waiting);
                }
                return CdcEngineClient.StopResult.done(waiting, location);
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return CdcEngineClient.StopResult.stillRunning(waiting);
            }
        }
        return CdcEngineClient.StopResult.stillRunning(waiting);
    }

    /** 已完成但没给路径：属于异常，如实报出来而不是当成成功。 */
    private static CdcEngineClient.StopResult locationMissing(String triggerId) {
        return CdcEngineClient.StopResult.failed(triggerId,
                "Flink 报告保存点已完成但未返回路径（operation.location 为空）");
    }

    /** Flink 要求 triggerId 为 32 位小写十六进制（官方 OpenAPI pattern {@code [0-9a-f]{32}}）。 */
    static String newTriggerId() {
        return java.util.UUID.randomUUID().toString().replace("-", "");
    }

    @Override
    public com.dataark.engine.flink.FlinkRestClient.SavepointOperation savepointOperation(
            String jobId, String triggerId) {
        if (!configured() || triggerId == null || triggerId.isBlank()) {
            return null;
        }
        return restClient.savepointOperation(jobId, triggerId);
    }

    @Override
    public String disposeSavepoint(String savepointPath, String triggerId) {
        // 删除是破坏性操作：引擎不可用时必须明确失败，不能"记一笔已删除"骗人
        requireConfigured();
        return restClient.disposeSavepoint(savepointPath, triggerId);
    }

    @Override
    public com.dataark.engine.flink.FlinkRestClient.SavepointOperation disposalOperation(String triggerId) {
        if (!configured() || triggerId == null || triggerId.isBlank()) {
            return null;
        }
        return restClient.disposalOperation(triggerId);
    }

    @Override
    public void cancel(String jobId) {
        requireConfigured();
        restClient.cancel(jobId);
    }

    /** 组装 CLI 参数；包级可见以便单测断言（尤其是「不得出现 -f」与保存点位置）。 */
    static List<String> buildCommand(EngineProperties properties, Path pipelineFile, String savepointPath) {
        return buildCommand(properties, pipelineFile, savepointPath, List.of());
    }

    /**
     * @param overrides 专属集群的端点参数；非空时**过滤掉**配置里的同类 -D，
     *                  避免"配了共享集群地址却又追加专属地址"导致提交到错的集群
     */
    static List<String> buildCommand(EngineProperties properties, Path pipelineFile,
                                     String savepointPath, List<String> overrides) {
        List<String> command = new ArrayList<>(FlinkCdcCli.submitCommand(
                Path.of(properties.flinkCdcHome()),
                pipelineFile,
                Path.of(properties.flinkHome())));

        // 作业级 checkpoint：**所有集群统一注入**（不只是专属集群）。
        // 依据（2026-12-12，反汇编 + JM 日志双向确认）：Flink CDC 3.7 的
        // MySqlSnapshotSplitAssigner.onFinishedSplits 在 currentParallelism == 1 时直接把
        // 状态置为 finished，并行度 > 1 时只打印 "waiting for a complete checkpoint"，
        // 必须等 notifyCheckpointComplete 才翻转；翻转之前 MySqlHybridSplitAssigner.getNext()
        // 永远不产出 binlog split ⇒ 快照写完后增量一条都不到，且作业仍显示 RUNNING。
        // CDC 默认 interval=Long.MAX_VALUE（等于不检查点），所以这一项是并行度 > 1 的**前提**。
        List<String> checkpoint = checkpointOptions(properties);
        boolean injectsCheckpoint = !checkpoint.isEmpty();

        for (String option : properties.clientOptions()) {
            if (option == null || option.isBlank()) {
                continue;
            }
            if (!overrides.isEmpty() && sameClusterOption(option)) {
                continue;
            }
            if (injectsCheckpoint && isCheckpointOption(option)) {
                // 平台统一注入 checkpoint 时，配置里的同类 -D 让位（两处各配一份会互相覆盖，
                // 且"到底哪个生效"在排障时最容易看错）
                continue;
            }
            command.add(option);
        }
        command.addAll(checkpoint);
        for (String option : overrides) {
            if (option != null && !option.isBlank()) {
                command.add(option);
            }
        }
        for (String jar : properties.jars()) {
            if (jar != null && !jar.isBlank()) {
                command.add("--jar");
                command.add(jar);
            }
        }
        if (savepointPath != null && !savepointPath.isBlank()) {
            command.add("-s");
            command.add(savepointPath);
        }
        return List.copyOf(command);
    }

    /** 从 CLI 输出解析 job id；找不到就明确失败（不允许「提交成功但不知道 jobId」）。 */
    static String parseJobId(String output) {
        Matcher matcher = JOB_ID.matcher(output == null ? "" : output);
        if (!matcher.find()) {
            throw new EngineException("提交输出中未找到 Job ID，请检查 CLI 输出：" + tail(output));
        }
        return matcher.group(1);
    }

    /**
     * 作业级 checkpoint 参数（并行度 > 1 能不能切增量的公共前提）。
     *
     * <p>默认 30s + EXACTLY_ONCE；可用 {@code dataark.engine.checkpoint-interval} 覆盖，
     * 配 {@code 0}/{@code off} 表示不注入（由运维在自己集群里统一下发）。
     *
     * <p>刻意**不**默认设置 {@code state.checkpoints.dir}：本地/容器环境里
     * {@code file://} 路径只在平台进程内可见，JM/TM 在别的容器里，指过去会让 checkpoint
     * 全部失败；而"checkpoint 一直失败"不会让作业失败，只会让"并行度 > 1 仍不切增量"
     * 更难查。需要跨重启保留状态时显式配 {@code dataark.engine.checkpoint-storage}。
     */
    static List<String> checkpointOptions(EngineProperties properties) {
        String interval = properties.checkpointIntervalOrNull();
        if (interval == null) {
            return List.of();
        }
        List<String> options = new ArrayList<>(4);
        options.add("-Dexecution.checkpointing.interval=" + interval);
        options.add("-Dexecution.checkpointing.mode=EXACTLY_ONCE");
        options.add("-Dstate.checkpoints.num-retained=" + properties.checkpointsRetained());
        String storage = properties.checkpointStorageOrNull();
        if (storage != null) {
            options.add("-Dstate.checkpoints.dir=" + storage);
        }
        return options;
    }

    /** 该 -D 是否属于 checkpoint 配置（注入生效时让配置里的同类项让位，避免重复/冲突）。 */
    static boolean isCheckpointOption(String option) {
        String lower = option == null ? "" : option.toLowerCase(Locale.ROOT);
        return lower.startsWith("-dexecution.checkpointing.") || lower.startsWith("-dstate.checkpoints.");
    }

    /** 该 -D 参数是否属于"集群寻址"（rest.address / rest.port / jobmanager.rpc.address）。 */
    static boolean sameClusterOption(String option) {
        String lower = option.toLowerCase(Locale.ROOT);
        return lower.startsWith("-drest.address=") || lower.startsWith("-drest.port=")
                || lower.startsWith("-djobmanager.rpc.address=");
    }

    /** 输出尾部脱敏：剔除包含 password/secret 的行，避免把凭据带进日志与响应。 */
    static String tail(String output) {
        if (output == null || output.isBlank()) {
            return "";
        }
        StringBuilder kept = new StringBuilder();
        for (String line : output.split("\\R")) {
            String lower = line.toLowerCase(Locale.ROOT);
            if (lower.contains("password") || lower.contains("secret")) {
                kept.append("[已脱敏]").append('\n');
                continue;
            }
            kept.append(line).append('\n');
        }
        String text = kept.toString().trim();
        return text.length() <= OUTPUT_TAIL ? text : text.substring(text.length() - OUTPUT_TAIL);
    }

    private void requireConfigured() {
        if (!properties.configured()) {
            throw new EngineException("CDC 引擎未配置（dataark.engine.*），无法提交或查询作业");
        }
    }

    private ProcessResult run(List<String> command) {
        Path stdout = null;
        try {
            stdout = Files.createTempFile("dataark-cdc-", ".log");
            ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
            builder.redirectOutput(stdout.toFile());
            Process process = builder.start();
            boolean finished = process.waitFor(properties.submitTimeout(), TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                throw new EngineException("提交超时（" + properties.submitTimeout() + "s），已强制结束 CLI 进程");
            }
            String output = Files.readString(stdout, StandardCharsets.UTF_8);
            return new ProcessResult(process.exitValue(), output);
        } catch (IOException e) {
            throw new EngineException("无法执行 Flink CDC CLI：" + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EngineException("提交被中断");
        } finally {
            if (stdout != null) {
                try {
                    Files.deleteIfExists(stdout);
                } catch (IOException ignored) {
                    log.warn("临时日志删除失败: {}", stdout.getFileName());
                }
            }
        }
    }

    private record ProcessResult(int exitCode, String output) {
    }
}
