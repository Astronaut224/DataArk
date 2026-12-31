package com.dataark.server.engine.cluster;

import com.dataark.server.config.EngineProperties;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 用**独立进程**拉起一套 standalone Flink（JM + TM）作为专属集群。
 *
 * <p>为什么是进程而不是容器：平台本来就要求配置 {@code dataark.engine.flink-home}
 * （提交要 {@code --flink-home}），直接用它起一套独立 conf 目录的 standalone 集群
 * 就得到了**独立 JVM**——这正是 S1 需要的隔离（Metaspace 不跨作业累积），
 * 且不引入 Docker socket / k8s 这种新的运行前提。容器实现可以由
 * {@link ClusterProvisioner} 的另一个实现提供，上层逻辑不用改。
 *
 * <p>关键实现约束（都踩过坑）：
 * <ul>
 *   <li>每套集群必须有**自己的 {@code FLINK_CONF_DIR/FLINK_LOG_DIR/FLINK_PID_DIR}**，
 *       否则会读共享集群的 conf、写同一个 pid 文件，互相覆盖；</li>
 *   <li>{@code taskmanager.memory.process.size} 不能低于 Flink 的派生下限
 *       （实测 768m 会失败：框架堆+off-heap+managed+network 已超过 total flink memory），
 *       默认给 1024m；</li>
 *   <li>必须显式配 {@code restart-strategy}：否则 TM 挂一次作业永久失败（GL2 实测）；</li>
 *   <li>REST/RPC 只绑 {@code 127.0.0.1}：管理端口不该暴露到网卡；</li>
 *   <li>启动失败要**带上日志尾部**抛出，否则只剩一个"超时"没法排障。</li>
 * </ul>
 */
@Component
public class ProcessClusterProvisioner implements ClusterProvisioner {

    private static final Logger log = LoggerFactory.getLogger(ProcessClusterProvisioner.class);

    private final DedicatedClusterProperties properties;
    private final EngineProperties engine;
    private final HttpClient http;

    public ProcessClusterProvisioner(DedicatedClusterProperties properties, EngineProperties engine) {
        this.properties = properties;
        this.engine = engine;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    }

    @Override
    public StartedCluster start(ClusterSpec spec) {
        if (engine.flinkHome() == null || engine.flinkHome().isBlank()) {
            throw new ClusterProvisionException(
                    "未配置 dataark.engine.flink-home，无法创建专属集群（提交与专属集群都需要它）");
        }
        Path flinkHome = Path.of(engine.flinkHome());
        Path bin = flinkHome.resolve("bin");
        if (!Files.isExecutable(bin.resolve("jobmanager.sh"))) {
            throw new ClusterProvisionException(
                    "flink-home 下找不到可执行的 bin/jobmanager.sh：" + flinkHome);
        }
        try {
            Path lib = prepareLib(spec);
            Path conf = Files.createDirectories(spec.baseDir().resolve("conf"));
            Path logs = Files.createDirectories(spec.baseDir().resolve("log"));
            Path pids = Files.createDirectories(spec.baseDir().resolve("pid"));
            Files.writeString(conf.resolve("flink-conf.yaml"), confYaml(spec), StandardCharsets.UTF_8);

            long jmPid = launch(bin.resolve("jobmanager.sh"), conf, logs, pids, lib,
                    "jobmanager.out");
            ClusterEndpoint endpoint = spec.endpoint();
            awaitJm(endpoint, logs.resolve("jobmanager.out"), jmPid);

            long tmPid = launch(bin.resolve("taskmanager.sh"), conf, logs, pids, lib,
                    "taskmanager.out");
            awaitTm(endpoint, logs.resolve("taskmanager.out"), tmPid, spec.slots());
            log.info("专属集群已就绪 cluster={} task={} v{} rest={} slots={} memory={}MiB",
                    spec.clusterId(), spec.taskId(), spec.taskVersion(), endpoint.restUrl(),
                    spec.slots(), properties.clusterMemoryMb());
            return new StartedCluster(spec.clusterId(), endpoint, jmPid, tmPid);
        } catch (IOException e) {
            throw new ClusterProvisionException("创建专属集群失败（文件操作）：" + e.getMessage(), e);
        }
    }

    /**
     * TM 进程丢失后，用同一实例的 conf/lib 重启 TM；JM 与 checkpoint 目录保持不变，
     * 作业由 Flink 的重启策略从 checkpoint 自动恢复。
     */
    @Override
    public long restartTaskManager(ClusterSpec spec) {
        if (engine.flinkHome() == null || engine.flinkHome().isBlank()) {
            throw new ClusterProvisionException(
                    "未配置 dataark.engine.flink-home，无法重启专属集群 TaskManager");
        }
        Path home = Path.of(engine.flinkHome());
        Path script = home.resolve("bin").resolve("taskmanager.sh");
        if (!Files.isExecutable(script)) {
            throw new ClusterProvisionException(
                    "flink-home 下找不到可执行的 bin/taskmanager.sh：" + home);
        }
        Path baseDir = spec.baseDir();
        Path conf = baseDir.resolve("conf");
        Path logs = baseDir.resolve("log");
        Path pids = baseDir.resolve("pid");
        Path lib = baseDir.resolve("lib");
        if (!Files.isDirectory(conf) || !Files.isRegularFile(conf.resolve("flink-conf.yaml"))
                || !Files.isDirectory(logs) || !Files.isDirectory(pids)
                || !Files.isDirectory(lib)) {
            throw new ClusterProvisionException(
                    "专属集群目录不完整，无法重启 TaskManager：" + baseDir);
        }
        long tmPid = -1;
        try {
            tmPid = launch(script, conf, logs, pids, lib, "taskmanager.out");
            awaitTm(spec.endpoint(), logs.resolve("taskmanager.out"), tmPid, spec.slots());
            log.info("专属集群 TaskManager 已重启 cluster={} task={} v{} tmPid={}",
                    spec.clusterId(), spec.taskId(), spec.taskVersion(), tmPid);
            return tmPid;
        } catch (IOException e) {
            if (tmPid > 0) {
                terminate(tmPid, 5);
            }
            throw new ClusterProvisionException(
                    "重启专属集群 TaskManager 失败（文件操作）：" + e.getMessage(), e);
        } catch (RuntimeException e) {
            if (tmPid > 0) {
                terminate(tmPid, 5);
            }
            throw e;
        }
    }

    /** 起一个 Flink 进程（start-foreground，PID 就是 JVM 本身）。 */
    private long launch(Path script, Path conf, Path logs, Path pids, Path lib, String outFile)
            throws IOException {
        ProcessBuilder builder = new ProcessBuilder(List.of(script.toString(), "start-foreground"));
        builder.environment().put("FLINK_CONF_DIR", conf.toString());
        builder.environment().put("FLINK_LIB_DIR", lib.toString());
        builder.environment().put("FLINK_LOG_DIR", logs.toString());
        builder.environment().put("FLINK_PID_DIR", pids.toString());
        // 日志按实例落盘：销毁前必须能把"为什么起不来/为什么挂"留下来（要求里的一条）
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.appendTo(logs.resolve(outFile).toFile()));
        Process process = builder.start();
        return process.pid();
    }

    /**
     * 为这一套专属集群准备独立 lib：Flink home/lib 的全部 jar；只有
     * {@link ClusterSpec#cdcConnectorsInLib()} 为 true（Flink SQL）时才额外加入
     * Flink CDC lib 中的 mysql/doris pipeline connector 与 mysql-connector-j。
     *
     * <p>为什么 CDC 任务不能加入这四类 JAR：Flink 默认
     * {@code classloader.parent-first-patterns.default} 含 {@code org.apache.flink.}，
     * 作业类加载器会优先从系统类路径加载 connector 类；connector 类又依赖
     * {@code flink-cdc-dist} 中的 {@code MetadataApplier}，而该 dist 不在集群 lib 中，
     * 于是专属集群提交时报 {@code NoClassDefFoundError}。若把 dist 也放进 lib，
     * 则同一 connector / DorisOptions 会被父类与 user JAR 各加载一份，出现
     * {@code ClassCastException}。CDC 任务由 CLI 把完整 user JAR 随作业上传，
     * 集群 lib 只需保留 Flink 自身 JAR；Flink SQL Client 不从 user JAR 上传这些
     * connector，因此仅 SQL 集群把它们放进 lib。
     *
     * <p>使用符号链接（不可用时退回复制）；连接器 jar 也供 SQL Client 进程通过
     * {@code FLINK_LIB_DIR} 加载。缺少 Flink 发行包或（SQL 场景的）连接器时启动前明确失败。
     */
    Path prepareLib(ClusterSpec spec) throws IOException {
        Path flinkHome = Path.of(engine.flinkHome());
        Path flinkLib = flinkHome.resolve("lib");
        if (!Files.isDirectory(flinkLib)) {
            throw new IOException("Flink home 缺少 lib 目录：" + flinkHome);
        }
        List<Path> flinkJars;
        try (var stream = Files.list(flinkLib)) {
            flinkJars = stream.filter(path -> path.getFileName().toString().endsWith(".jar"))
                    .sorted().toList();
        }
        if (flinkJars.stream().noneMatch(path -> path.getFileName().toString()
                .startsWith("flink-dist"))) {
            throw new IOException("Flink lib 缺少 flink-dist jar：" + flinkLib);
        }
        List<Path> cdcJars = List.of();
        if (spec.cdcConnectorsInLib()) {
            if (engine.flinkCdcHome() == null || engine.flinkCdcHome().isBlank()) {
                throw new IOException("未配置 dataark.engine.flink-cdc-home，无法准备 Flink SQL 连接器");
            }
            Path cdcHome = Path.of(engine.flinkCdcHome());
            Path cdcLib = cdcHome.resolve("lib");
            if (!Files.isDirectory(cdcLib)) {
                throw new IOException("Flink CDC home 缺少 lib 目录：" + cdcHome);
            }
            try (var stream = Files.list(cdcLib)) {
                cdcJars = stream.filter(path -> {
                    String name = path.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
                    return name.endsWith(".jar") && (name.startsWith("flink-cdc-pipeline-connector-mysql")
                            || name.startsWith("flink-cdc-pipeline-connector-doris")
                            || name.startsWith("mysql-connector-j"));
                }).sorted().toList();
            }
            boolean mysql = cdcJars.stream().anyMatch(path -> path.getFileName().toString()
                    .startsWith("flink-cdc-pipeline-connector-mysql"));
            boolean doris = cdcJars.stream().anyMatch(path -> path.getFileName().toString()
                    .startsWith("flink-cdc-pipeline-connector-doris"));
            boolean driver = cdcJars.stream().anyMatch(path -> path.getFileName().toString()
                    .startsWith("mysql-connector-j"));
            if (!mysql || !doris || !driver) {
                throw new IOException("Flink CDC lib 缺少 mysql/doris connector 或 mysql-connector-j："
                        + cdcLib);
            }
        }
        Path target = Files.createDirectories(spec.baseDir().resolve("lib"));
        List<Path> all = new ArrayList<>(flinkJars);
        all.addAll(cdcJars);
        for (Path source : all) {
            Path link = target.resolve(source.getFileName().toString());
            if (Files.exists(link)) {
                continue;
            }
            try {
                Files.createSymbolicLink(link, source.toAbsolutePath());
            } catch (UnsupportedOperationException | IOException | SecurityException e) {
                Files.copy(source, link);
            }
        }
        return target;
    }

    private void awaitJm(ClusterEndpoint endpoint, Path logFile, long pid) {
        long deadline = System.nanoTime()
                + Duration.ofSeconds(properties.startTimeoutSeconds()).toNanos();
        while (System.nanoTime() < deadline) {
            if (!ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) {
                throw new ClusterProvisionException(
                        "JobManager 进程启动即退出（pid=" + pid + "）：" + tail(logFile));
            }
            if (overviewOk(endpoint)) {
                return;
            }
            sleep(500);
        }
        throw new ClusterProvisionException("JobManager 在 " + properties.startTimeoutSeconds()
                + "s 内没有就绪（" + endpoint.restUrl() + "）：" + tail(logFile));
    }

    private void awaitTm(ClusterEndpoint endpoint, Path logFile, long pid, int slots) {
        long deadline = System.nanoTime()
                + Duration.ofSeconds(properties.startTimeoutSeconds()).toNanos();
        while (System.nanoTime() < deadline) {
            if (!ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) {
                throw new ClusterProvisionException(
                        "TaskManager 进程启动即退出（pid=" + pid + "）：" + tail(logFile));
            }
            String overview = get(endpoint.restUrl() + "/overview");
            if (overview != null && taskManagers(overview) >= 1
                    && slotsAvailable(overview) >= Math.max(1, slots)) {
                return;
            }
            sleep(500);
        }
        throw new ClusterProvisionException("TaskManager 在 " + properties.startTimeoutSeconds()
                + "s 内没有注册成功（slots 需求 " + slots + "）：" + tail(logFile));
    }

    @Override
    public void stop(StartedCluster cluster, int graceSeconds) {
        // 先停 TM 再停 JM：反过来的话 TM 会先看到 JM 失联并刷一堆错误日志
        terminate(cluster.tmPid(), graceSeconds);
        terminate(cluster.jmPid(), graceSeconds);
    }

    /** 终止一个进程及其子进程；进程已不存在视为成功（幂等）。 */
    private void terminate(long pid, int graceSeconds) {
        ProcessHandle.of(pid).ifPresent(handle -> {
            List<ProcessHandle> descendants = handle.descendants().toList();
            descendants.forEach(ProcessHandle::destroy);
            handle.destroy();
            try {
                handle.onExit().get(Math.max(1, graceSeconds), TimeUnit.SECONDS);
            } catch (Exception ignored) {
                handle.destroyForcibly();
                try {
                    handle.onExit().get(5, TimeUnit.SECONDS);
                } catch (Exception ignoredAgain) {
                    log.warn("进程 pid={} 强制终止后仍未退出，可能成为孤儿（巡检会继续尝试回收）", pid);
                }
            }
        });
    }

    @Override
    public boolean healthy(ClusterEndpoint endpoint) {
        return endpoint != null && overviewOk(endpoint);
    }

    private boolean overviewOk(ClusterEndpoint endpoint) {
        return get(endpoint.restUrl() + "/overview") != null;
    }

    private String get(String url) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(3)).GET().build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            return response.statusCode() == 200 ? response.body() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 极简 JSON 取值：Flink /overview 是固定小对象，不值得为此引依赖。 */
    static int taskManagers(String overview) {
        return intField(overview, "taskmanagers");
    }

    static int slotsAvailable(String overview) {
        return intField(overview, "slots-available");
    }

    static int intField(String json, String field) {
        if (json == null) {
            return -1;
        }
        String needle = "\"" + field + "\"";
        int at = json.indexOf(needle);
        if (at < 0) {
            return -1;
        }
        int colon = json.indexOf(':', at + needle.length());
        if (colon < 0) {
            return -1;
        }
        int index = colon + 1;
        while (index < json.length() && Character.isWhitespace(json.charAt(index))) {
            index++;
        }
        int start = index;
        while (index < json.length() && Character.isDigit(json.charAt(index))) {
            index++;
        }
        return start == index ? -1 : Integer.parseInt(json.substring(start, index));
    }

    private static String tail(Path logFile) {
        try {
            if (!Files.exists(logFile)) {
                return "（没有日志文件）";
            }
            String text = Files.readString(logFile, StandardCharsets.UTF_8);
            return text.length() <= 1500 ? text : text.substring(text.length() - 1500);
        } catch (IOException e) {
            return "（日志读取失败：" + e.getMessage() + "）";
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ClusterProvisionException("等待集群就绪被中断");
        }
    }

    /** 生成该实例的 flink-conf.yaml（内容与共享集群保持同构，便于排障时对照）。 */
    String confYaml(ClusterSpec spec) {
        String base = """
                # 由 DataArk 为专属集群生成（cluster=%s task=%s v%d run=%s）
                jobmanager.rpc.address: 127.0.0.1
                jobmanager.rpc.port: %d
                jobmanager.bind-host: 127.0.0.1
                jobmanager.memory.process.size: %dm
                jobmanager.memory.jvm-metaspace.size: %dm
                rest.address: 127.0.0.1
                rest.bind-address: 127.0.0.1
                rest.port: %d
                taskmanager.memory.process.size: %dm
                taskmanager.memory.jvm-metaspace.size: %dm
                taskmanager.numberOfTaskSlots: %d
                taskmanager.bind-host: 127.0.0.1
                taskmanager.host: 127.0.0.1
                parallelism.default: %d
                state.checkpoints.dir: %s
                state.savepoints.dir: %s
                restart-strategy.type: fixed-delay
                restart-strategy.fixed-delay.attempts: 10
                restart-strategy.fixed-delay.delay: 10s
                """.formatted(spec.clusterId(), spec.taskId(), spec.taskVersion(), spec.runId(),
                spec.rpcPort(), spec.jmMemoryMb(), spec.jmMetaspaceMb(), spec.restPort(),
                spec.tmMemoryMb(), spec.tmMetaspaceMb(), spec.slots(), spec.slots(),
                spec.checkpointDir(), spec.savepointDir() == null || spec.savepointDir().isBlank()
                        ? "file://" + spec.baseDir().resolve("savepoints").toAbsolutePath()
                        : spec.savepointDir());
        if (spec.checkpointsRetained() <= 0) {
            return base;
        }
        return base + "execution.checkpointing.num-retained: "
                + spec.checkpointsRetained() + "\n";
    }
}
