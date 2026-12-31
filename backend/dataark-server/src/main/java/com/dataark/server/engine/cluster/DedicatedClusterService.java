package com.dataark.server.engine.cluster;

import com.dataark.server.common.api.ApiException;
import com.dataark.server.config.EngineProperties;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 专属集群（S1 方案 A）的生命周期、容量准入与回收。
 *
 * <p><b>不做的事</b>：不改任务业务语义、不动共享集群、不做全量迁移。
 * 只回答"这个任务要不要自己的 JM+TM、资源够不够、作业停了怎么收干净"。
 *
 * <p><b>为什么容量按配置内存算</b>：JVM 的 RSS 随 GC 波动，按 RSS 判定会同一时刻给出
 * 两个不同结论；配置值是确定值，先用它做硬边界，实测量（JM/TM 实际消耗）只用于核对与告警。
 *
 * <p><b>失败处理</b>：创建失败 → 记 FAILED + 保留日志并尝试回收；提交失败 → 由调用方决定
 * 是否释放；平台重启 → {@link #reconcileOnStartup()} 先把"该在的"接管、把"已死的"标记并清理。
 */
@Service
public class DedicatedClusterService {

    private static final Logger log = LoggerFactory.getLogger(DedicatedClusterService.class);

    private final DedicatedClusterProperties properties;
    private final EngineProperties engine;
    private final ClusterInstanceRepository repository;
    private final ClusterProvisioner provisioner;
    private final AtomicBoolean reconciling = new AtomicBoolean(false);
    /** 集群释放与 TM 自动重启必须串行，否则可能在销毁后又被巡检拉起一个 TM。 */
    private final Object lifecycleMonitor = new Object();

    public DedicatedClusterService(DedicatedClusterProperties properties, EngineProperties engine,
                                   ClusterInstanceRepository repository,
                                   ClusterProvisioner provisioner) {
        this.properties = properties;
        this.engine = engine;
        this.repository = repository;
        this.provisioner = provisioner;
    }

    public boolean enabled() {
        return properties.enabled();
    }

    public DedicatedClusterProperties properties() {
        return properties;
    }

    /**
     * 为一个运行获取可用集群：能复用就复用（同一任务版本重复提交/重试不该起两套），
     * 否则过准入后创建。
     *
     * @throws ApiException 未开启、容量不足或创建失败（都给出可操作的数字与下一步）
     */
    public ClusterEndpoint acquire(String taskId, int taskVersion, String runId, int parallelism) {
        return acquire(taskId, taskVersion, runId, parallelism, 0);
    }

    /**
     * 获取集群，并把本运行的 checkpoint 保留数写入新集群配置。
     *
     * <p>保留数在 Flink 1.20.1 是集群级配置，SQL {@code SET} 不会改变它；专属集群按运行
     * 创建，因此在这里写入 {@code flink-conf.yaml}。0 表示沿用 Flink 默认。
     */
    public ClusterEndpoint acquire(String taskId, int taskVersion, String runId, int parallelism,
                                   int checkpointsRetained) {
        return acquire(taskId, taskVersion, runId, parallelism, checkpointsRetained, false);
    }

    /**
     * 获取集群，并显式指定是否把 CDC connector 放进集群 lib。
     *
     * <p>CDC/ETL 任务必须为 {@code false}：CLI 会把完整的 CDC user JAR 随作业上传，
     * 集群 lib 只保留 Flink 自身 JAR，避免父类加载器抢先加载 connector 类。
     * Flink SQL Client 依赖 {@code FLINK_LIB_DIR} 中的 mysql/doris connector，传 {@code true}。
     */
    public ClusterEndpoint acquire(String taskId, int taskVersion, String runId, int parallelism,
                                   int checkpointsRetained, boolean cdcConnectorsInLib) {
        if (!properties.enabled()) {
            throw ApiException.badRequest("专属执行模式未开启：请先在配置里打开 dataark.engine.dedicated.enabled，"
                    + "或把任务改回共享模式（不做任何架构变更）");
        }
        Optional<ClusterInstance> reusable = repository.findActiveByTask(taskId)
                .filter(instance -> instance.status() == ClusterStatus.RUNNING)
                .filter(instance -> instance.taskVersion() == taskVersion);
        if (reusable.isPresent()) {
            ClusterInstance instance = reusable.get();
            if (provisioner.healthy(instance.endpoint())) {
                // 复用：把 run 重新绑定到这套集群（作业还没提交，绑定语义没变）
                ClusterInstance rebound = new ClusterInstance(instance.id(), instance.taskId(),
                        instance.taskVersion(), runId, instance.status(), instance.restUrl(),
                        instance.restPort(), instance.rpcPort(), instance.jmPid(), instance.tmPid(),
                        instance.stateDir(), instance.jmMemoryMb(), instance.tmMemoryMb(),
                        instance.slots(), null, instance.createdAt(), Instant.now());
                repository.update(rebound);
                log.info("复用专属集群 cluster={} task={} v{} run={}", instance.id(), taskId,
                        taskVersion, runId);
                return instance.endpoint();
            }
            // 记录在但不健康：先回收再新建，不能把作业提交到一个死集群上
            log.warn("专属集群 {} 不可用（REST 探测失败），先回收再重建", instance.id());
            release(instance.id(), "复用前探测不健康");
        }

        admit(parallelism);
        int[] ports = allocatePorts();
        String clusterId = "cl_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Path baseDir = Path.of(properties.stateDir()).toAbsolutePath().resolve("clusters")
                .resolve(clusterId);
        Instant now = Instant.now();
        ClusterInstance instance = new ClusterInstance(clusterId, taskId, taskVersion, runId,
                ClusterStatus.PROVISIONING, "http://127.0.0.1:" + ports[0], ports[0], ports[1],
                0, 0, baseDir.toString(), properties.jmMemoryMb(), properties.tmMemoryMb(),
                parallelism, null, now, now);
        repository.insert(instance);

        ClusterSpec spec = specOf(instance, checkpointsRetained, cdcConnectorsInLib);
        try {
            ClusterProvisioner.StartedCluster started = provisioner.start(spec);
            ClusterInstance running = new ClusterInstance(clusterId, taskId, taskVersion, runId,
                    ClusterStatus.RUNNING, started.endpoint().restUrl(), ports[0], ports[1],
                    started.jmPid(), started.tmPid(), baseDir.toString(),
                    properties.jmMemoryMb(), properties.tmMemoryMb(), parallelism, null, now,
                    Instant.now());
            repository.update(running);
            log.info("专属集群创建完成 cluster={} task={} v{} rest={} jmPid={} tmPid={}",
                    clusterId, taskId, taskVersion, started.endpoint().restUrl(),
                    started.jmPid(), started.tmPid());
            return started.endpoint();
        } catch (RuntimeException e) {
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            ClusterInstance failed = instance.with(ClusterStatus.FAILED, message, Instant.now());
            repository.update(failed);
            // 起了一半的进程必须收掉，否则失败一次泄漏一套 JVM
            safeStop(instance, 5);
            log.warn("专属集群创建失败 cluster={}：{}", clusterId, message);
            throw ApiException.conflict("创建专属集群失败：" + message
                    + "（实例 " + clusterId + " 已标记 FAILED，日志保留在 "
                    + baseDir.resolve("log") + "）");
        }
    }

    /**
     * 容量检查：数量与内存两条硬边界，数字直接写进拒绝文案（便于运维直接调参）。
     *
     * <p>服务调用方在创建运行记录前先读取本方法，可把容量拒绝变成稳定错误码且不落运行/集群；
     * {@link #admit(int)} 仍在获取集群时兜底，防止并发启动之间的竞态。
     */
    public Optional<String> capacityProblem() {
        List<ClusterInstance> consuming = repository.findConsuming();
        int max = properties.effectiveMaxClusters();
        if (consuming.size() >= max) {
            return Optional.of("专属集群数量已达上限：" + consuming.size() + "/" + max
                    + "（上限取 max-clusters 与内存预算折算的较小值）。可先停掉不用的专属任务，"
                    + "或调大 dataark.engine.dedicated.max-clusters / memory-budget-mb");
        }
        int used = consuming.stream().mapToInt(ClusterInstance::memoryMb).sum();
        int budget = properties.memoryBudgetMb();
        if (used + properties.clusterMemoryMb() > budget) {
            return Optional.of("专属集群内存不足：已用 " + used + " MiB / 预算 " + budget
                    + " MiB，本次需要 " + properties.clusterMemoryMb() + " MiB（JM "
                    + properties.jmMemoryMb() + " + TM " + properties.tmMemoryMb() + "）。"
                    + "可先释放空闲的专属任务，或调大 dataark.engine.dedicated.memory-budget-mb");
        }
        return Optional.empty();
    }

    /** 容量准入：数量与内存两条硬边界，数字直接写进拒绝文案（便于运维直接调参）。 */
    void admit(int parallelism) {
        capacityProblem().ifPresent(message -> {
            throw ApiException.conflict(message);
        });
        if (parallelism > Math.max(1, properties.effectiveMaxClusters() * 4)) {
            log.debug("专属集群并行度 {} 由单集群 slot 上限决定", parallelism);
        }
    }

    /** 端口分配：先取数据库里没被登记、且本机真的空闲的端口；一次分配一对（REST/RPC）。 */
    int[] allocatePorts() {
        for (int offset = 0; offset < properties.restPortCount(); offset++) {
            int rest = properties.restPortStart() + offset;
            int rpcOffset = offset % properties.rpcPortCount();
            int rpc = properties.rpcPortStart() + rpcOffset;
            if (repository.portTaken(rest, rpc)) {
                continue;
            }
            if (portFree(rest) && portFree(rpc)) {
                return new int[]{rest, rpc};
            }
        }
        throw ApiException.conflict("专属集群端口耗尽：REST " + properties.restPortStart() + "-"
                + (properties.restPortEnd() - 1) + "，RPC " + properties.rpcPortStart() + "-"
                + (properties.rpcPortEnd() - 1) + "。可扩大端口段或释放不再使用的实例");
    }

    static boolean portFree(int port) {
        try (ServerSocket socket = new ServerSocket(port, 1, InetAddress.getByName("127.0.0.1"))) {
            socket.setReuseAddress(false);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * 释放一个实例：先停进程，再归档日志，最后标记 DESTROYED。
     *
     * <p>checkpoint 目录**不删**：它可能正是"重启后恢复"要用的状态；
     * 日志**移到 logs/ 下保留**：销毁前保留诊断信息是硬要求（出事时只剩一个 404 最难查）。
     */
    public void release(String clusterId, String reason) {
        synchronized (lifecycleMonitor) {
            releaseLocked(clusterId, reason);
        }
    }

    private void releaseLocked(String clusterId, String reason) {
        ClusterInstance instance = repository.findById(clusterId).orElse(null);
        if (instance == null) {
            log.warn("释放专属集群时找不到实例 {}（可能已被清理）", clusterId);
            return;
        }
        if (instance.status() == ClusterStatus.DESTROYED) {
            return;
        }
        repository.update(instance.with(ClusterStatus.STOPPING, reason, Instant.now()));
        safeStop(instance, properties.stopGraceSeconds());
        archiveLogs(instance);
        repository.update(new ClusterInstance(instance.id(), instance.taskId(),
                instance.taskVersion(), instance.runId(), ClusterStatus.DESTROYED,
                instance.restUrl(), instance.restPort(), instance.rpcPort(), instance.jmPid(),
                instance.tmPid(), instance.stateDir(), instance.jmMemoryMb(),
                instance.tmMemoryMb(), instance.slots(), reason, instance.createdAt(),
                Instant.now()));
        log.info("专属集群已销毁 cluster={} reason={}", clusterId, reason);
    }

    /**
     * 巡检所有 RUNNING 实例：TM 进程不存在时用同一实例 conf/lib 重启 TM 并更新 PID。
     *
     * <p>只检查进程句柄，不依赖 REST overview：overview 在 TM 全丢时仍可能返回 200。
     * JM/端口/目录都已失效的实例不在本方法处理范围，留给启动收敛与运行状态机。
     */
    public SuperviseReport superviseTaskManagers() {
        if (!properties.enabled()) {
            return new SuperviseReport(0, 0, 0, "专属集群未开启，跳过");
        }
        synchronized (lifecycleMonitor) {
            int checked = 0;
            int restarted = 0;
            int failed = 0;
            for (ClusterInstance candidate : repository.findUnfinished()) {
                if (candidate.status() != ClusterStatus.RUNNING) {
                    continue;
                }
                checked++;
                if (processAlive(candidate.tmPid())) {
                    continue;
                }
                ClusterInstance current = repository.findById(candidate.id()).orElse(null);
                if (current == null || current.status() != ClusterStatus.RUNNING
                        || processAlive(current.tmPid())) {
                    continue;
                }
                if (!processAlive(current.jmPid())) {
                    log.warn("专属集群 TaskManager 丢失且 JobManager 进程也不在，跳过 TM 重启 "
                                    + "cluster={} jmPid={} tmPid={}",
                            current.id(), current.jmPid(), current.tmPid());
                    continue;
                }
                try {
                    // 重启 TM 复用已有 conf，不重新生成；保留数保持创建时的值。
                    long tmPid = provisioner.restartTaskManager(specOf(current, 0));
                    repository.update(current.withTaskManager(tmPid,
                            "TaskManager 进程丢失（pid=" + current.tmPid()
                                    + "），已自动重启（pid=" + tmPid + "）",
                            Instant.now()));
                    restarted++;
                    log.warn("专属集群 TaskManager 丢失并已重启 cluster={} oldTmPid={} newTmPid={}",
                            current.id(), current.tmPid(), tmPid);
                } catch (RuntimeException e) {
                    failed++;
                    String message = e.getMessage() == null
                            ? e.getClass().getSimpleName() : e.getMessage();
                    repository.update(current.with(ClusterStatus.RUNNING,
                            "TaskManager 自动重启失败：" + message, Instant.now()));
                    log.warn("专属集群 TaskManager 自动重启失败 cluster={} tmPid={}: {}",
                            current.id(), current.tmPid(), message);
                }
            }
            return new SuperviseReport(checked, restarted, failed,
                    "巡检 " + checked + "、重启 " + restarted + "、失败 " + failed);
        }
    }

    private ClusterSpec specOf(ClusterInstance instance, int checkpointsRetained) {
        return specOf(instance, checkpointsRetained, false);
    }

    private ClusterSpec specOf(ClusterInstance instance, int checkpointsRetained,
                               boolean cdcConnectorsInLib) {
        Path baseDir = Path.of(instance.stateDir()).toAbsolutePath();
        Path checkpointDir = Path.of(properties.stateDir()).toAbsolutePath().resolve("checkpoints")
                .resolve(instance.id());
        return new ClusterSpec(instance.id(), instance.taskId(), instance.taskVersion(),
                instance.runId(), instance.slots(), instance.jmMemoryMb(), instance.tmMemoryMb(),
                properties.jmMetaspaceMb(), properties.tmMetaspaceMb(), instance.restPort(),
                instance.rpcPort(), baseDir, checkpointDir.toUri().toString(),
                engine.savepointDirectory(), checkpointsRetained, cdcConnectorsInLib);
    }

    static boolean processAlive(long pid) {
        return pid > 0 && ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    private void safeStop(ClusterInstance instance, int graceSeconds) {
        ClusterProvisioner.StartedCluster handle = new ClusterProvisioner.StartedCluster(
                instance.id(), instance.endpoint(), instance.jmPid(), instance.tmPid());
        try {
            provisioner.stop(handle, graceSeconds);
        } catch (RuntimeException e) {
            log.warn("停止专属集群 {} 时出错（继续回收目录）：{}", instance.id(), e.getMessage());
        }
        killResidual(instance);
        deleteQuietly(Path.of(instance.stateDir()).resolve("conf"));
        deleteQuietly(Path.of(instance.stateDir()).resolve("pid"));
        // 每套专属集群的 lib 是独立目录（符号链接/复制），随实例释放一并清理。
        deleteRecursively(Path.of(instance.stateDir()).resolve("lib"));
    }

    /** 兜底：按命令行匹配把残留进程杀掉（平台重启后没有 Process 句柄，只能这样找）。 */
    private void killResidual(ClusterInstance instance) {
        String marker = Path.of(instance.stateDir()).toAbsolutePath().toString();
        ProcessHandle.allProcesses()
                .filter(handle -> handle.info().commandLine().orElse("").contains(marker))
                .forEach(handle -> {
                    handle.descendants().forEach(ProcessHandle::destroy);
                    handle.destroy();
                    try {
                        handle.onExit().get(Duration.ofSeconds(5).toSeconds(),
                                java.util.concurrent.TimeUnit.SECONDS);
                    } catch (Exception e) {
                        handle.destroyForcibly();
                    }
                });
    }

    private void archiveLogs(ClusterInstance instance) {
        Path logDir = Path.of(instance.stateDir()).resolve("log");
        if (!Files.isDirectory(logDir)) {
            return;
        }
        Path target = Path.of(properties.stateDir()).toAbsolutePath().resolve("logs")
                .resolve(instance.id());
        try {
            Files.createDirectories(target.getParent());
            if (Files.exists(target)) {
                return;
            }
            Files.move(logDir, target);
        } catch (IOException e) {
            log.warn("归档专属集群日志失败 {}：{}", logDir, e.getMessage());
        }
    }

    /** 作业结束/任务删除时按运行释放。 */
    public void releaseByRun(String runId, String reason) {
        repository.findActiveByRun(runId).ifPresent(instance -> release(instance.id(), reason));
    }

    public void releaseByTask(String taskId, String reason) {
        repository.findActiveByTask(taskId).ifPresent(instance -> release(instance.id(), reason));
    }

    public Optional<ClusterInstance> findByRun(String runId) {
        return repository.findActiveByRun(runId);
    }

    public List<ClusterInstance> list() {
        return repository.findAll();
    }

    /** 仍占用容量、可能需要回收的实例；供终态运行的释放重试使用。 */
    public List<ClusterInstance> activeInstances() {
        return repository.findConsuming();
    }

    public Optional<ClusterInstance> find(String clusterId) {
        return repository.findById(clusterId);
    }

    /**
     * 容量视图（界面「资源监控」与准入共用同一个口径）。
     *
     * <p>注意两个清单的语义不同：**计数/内存只算仍在占资源的状态**（准入必须这么做），
     * 而**展示清单包含已销毁/已丢失的实例**——否则运维看不到"刚才那套是怎么没的"，
     * 现场只剩一个空列表（本接口第一版就是这样，导致验收脚本看不到 DESTROYED 记录）。
     */
    public Capacity capacity() {
        List<ClusterInstance> consuming = repository.findConsuming();
        int used = consuming.stream().mapToInt(ClusterInstance::memoryMb).sum();
        return new Capacity(properties.enabled(), consuming.size(),
                properties.effectiveMaxClusters(), used, properties.memoryBudgetMb(),
                properties.clusterMemoryMb(), properties.jmMemoryMb(), properties.tmMemoryMb(),
                properties.jmMetaspaceMb(), properties.tmMetaspaceMb(), repository.findAll());
    }

    /**
     * 平台重启后的状态识别与恢复（ApplicationRunner 调用）。
     *
     * <p>三类处理：
     * <ol>
     *   <li>实例还活着（REST 能答）→ **接管**：保留记录与端口，作业可以继续跑；
     *       不做这一步会重复创建、并把正在同步的任务丢掉；</li>
     *   <li>记录在、进程不在 → 标 LOST 并清理残留（这是"孤儿实例"的主要来源）；</li>
     *   <li>目录在、记录不在 → 杀残留进程并删目录（崩溃在 insert 与 start 之间）。</li>
     * </ol>
     */
    public ReconcileReport reconcileOnStartup() {
        if (!properties.enabled()) {
            return new ReconcileReport(0, 0, 0, "专属集群未开启，跳过");
        }
        if (!reconciling.compareAndSet(false, true)) {
            return new ReconcileReport(0, 0, 0, "已有巡检在执行");
        }
        try {
            int adopted = 0;
            int lost = 0;
            for (ClusterInstance instance : repository.findUnfinished()) {
                if (provisioner.healthy(instance.endpoint())) {
                    if (instance.status() != ClusterStatus.RUNNING) {
                        repository.update(instance.with(ClusterStatus.RUNNING, null, Instant.now()));
                    }
                    adopted++;
                    log.info("接管专属集群 cluster={} task={} v{}（平台重启后仍然可用）",
                            instance.id(), instance.taskId(), instance.taskVersion());
                } else {
                    safeStop(instance, 5);
                    archiveLogs(instance);
                    repository.update(instance.with(ClusterStatus.LOST,
                            "平台重启后探测不到（进程已退出或被清理）", Instant.now()));
                    lost++;
                    log.warn("专属集群 cluster={} 已不可用，标记 LOST 并回收残留", instance.id());
                }
            }
            int orphans = cleanupOrphans();
            return new ReconcileReport(adopted, lost, orphans,
                    "接管 " + adopted + "、标记 LOST " + lost + "、清理孤儿 " + orphans);
        } finally {
            reconciling.set(false);
        }
    }

    /** 清理"目录在、台账里没有"的残留（崩溃窗口 + 人工删库都会留下这种）。 */
    public int cleanupOrphans() {
        if (!properties.enabled()) {
            return 0;
        }
        Path root = Path.of(properties.stateDir()).toAbsolutePath().resolve("clusters");
        if (!Files.isDirectory(root)) {
            pruneOldLogs();
            return 0;
        }
        int cleaned = 0;
        try (Stream<Path> dirs = Files.list(root)) {
            for (Path dir : dirs.filter(Files::isDirectory).toList()) {
                String id = dir.getFileName().toString();
                if (repository.findById(id).isPresent()) {
                    continue;
                }
                killByMarker(dir);
                deleteRecursively(dir);
                cleaned++;
                log.warn("清理专属集群孤儿目录 {}", dir);
            }
        } catch (IOException e) {
            log.warn("扫描专属集群目录失败：{}", e.getMessage());
        }
        pruneOldLogs();
        return cleaned;
    }

    private void killByMarker(Path dir) {
        String marker = dir.toAbsolutePath().toString();
        ProcessHandle.allProcesses()
                .filter(handle -> handle.info().commandLine().orElse("").contains(marker))
                .forEach(handle -> {
                    handle.descendants().forEach(ProcessHandle::destroy);
                    handle.destroy();
                });
    }

    /** 日志保留期：过期归档删掉，避免长期运行时无限增长。 */
    private void pruneOldLogs() {
        int days = properties.logRetentionDays();
        Path logs = Path.of(properties.stateDir()).toAbsolutePath().resolve("logs");
        if (!Files.isDirectory(logs)) {
            return;
        }
        Instant cutoff = Instant.now().minus(Duration.ofDays(Math.max(1, days)));
        try (Stream<Path> dirs = Files.list(logs)) {
            dirs.filter(Files::isDirectory).forEach(dir -> {
                try {
                    if (Files.getLastModifiedTime(dir).toInstant().isBefore(cutoff)) {
                        deleteRecursively(dir);
                    }
                } catch (IOException ignored) {
                    log.debug("读取日志目录时间失败：{}", dir);
                }
            });
        } catch (IOException e) {
            log.debug("清理过期日志失败：{}", e.getMessage());
        }
    }

    static void deleteRecursively(Path root) {
        try (Stream<Path> walk = Files.walk(root)) {
            List<Path> paths = new ArrayList<>(walk.sorted(Comparator.reverseOrder()).toList());
            for (Path path : paths) {
                deleteQuietly(path);
            }
        } catch (IOException e) {
            log.debug("递归删除 {} 失败：{}", root, e.getMessage());
        }
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            log.debug("删除 {} 失败：{}", path, e.getMessage());
        }
    }

    /** 容量快照（界面与准入同一口径）。 */
    public record Capacity(
            boolean enabled,
            int clusters,
            int maxClusters,
            int usedMemoryMb,
            int budgetMemoryMb,
            int clusterMemoryMb,
            int jmMemoryMb,
            int tmMemoryMb,
            int jmMetaspaceMb,
            int tmMetaspaceMb,
            List<ClusterInstance> instances) {
    }

    /** 启动收敛结果（写日志/界面，便于确认"上一次没收拾干净的东西处理掉了"）。 */
    public record ReconcileReport(int adopted, int lost, int orphans, String summary) {
    }

    /** TM 巡检结果；restarted 是本轮成功重启的 TM 数，failed 会在下一轮继续重试。 */
    public record SuperviseReport(int checked, int restarted, int failed, String summary) {
    }
}
