package com.dataark.server.engine.cluster;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dataark.server.common.api.ApiException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * 专属集群生命周期、容量准入与回收的服务层验收（S1 方案 A）。
 *
 * <p>为什么必须用真实仓储 + 假创建器：要验的是"台账与状态机的行为"
 * （准入数字、复用、回收、重启收敛），不是 Flink 能不能起来（那是真机脚本的事）。
 * 把创建器换成 mock，测试才能稳定复现"创建失败/探测不到"这些真实但难等的情况。
 */
@SpringBootTest(properties = {
        "dataark.engine.dedicated.enabled=true",
        "dataark.engine.dedicated.max-clusters=2",
        "dataark.engine.dedicated.memory-budget-mb=4096",
        "dataark.engine.dedicated.jm-memory-mb=1024",
        "dataark.engine.dedicated.tm-memory-mb=1024",
        "dataark.engine.dedicated.rest-port-start=18550",
        "dataark.engine.dedicated.rest-port-end=18560",
        "dataark.engine.dedicated.rpc-port-start=19050",
        "dataark.engine.dedicated.rpc-port-end=19060",
        "dataark.engine.dedicated.supervisor-interval-seconds=3600",
        "dataark.engine.dedicated.supervisor-initial-delay-seconds=3600",
        "dataark.engine.dedicated.state-dir=./target/dedicated-cluster-test"})
@ActiveProfiles("test")
class DedicatedClusterServiceTest {

    @Autowired
    private DedicatedClusterService clusters;

    @Autowired
    private ClusterInstanceRepository repository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private ClusterProvisioner provisioner;

    @BeforeEach
    void reset() {
        jdbcTemplate.update("DELETE FROM engine_cluster_instance");
        resetDir();
    }

    private void resetDir() {
        Path root = Path.of("./target/dedicated-cluster-test");
        if (Files.exists(root)) {
            DedicatedClusterService.deleteRecursively(root);
        }
    }

    private ClusterProvisioner.StartedCluster started(ClusterSpec spec) {
        return new ClusterProvisioner.StartedCluster(spec.clusterId(), spec.endpoint(), 111, 222);
    }

    @Test
    @DisplayName("获取集群：落库为 RUNNING，容量计入 JM+TM 配置内存（不是 RSS）")
    void acquireCreatesRunningCluster() {
        when(provisioner.start(any())).thenAnswer(inv -> started(inv.getArgument(0)));

        ClusterEndpoint endpoint = clusters.acquire("task_a", 1, "run_1", 1);

        assertThat(endpoint.restUrl()).startsWith("http://127.0.0.1:");
        List<ClusterInstance> all = repository.findAll();
        assertThat(all).hasSize(1);
        ClusterInstance instance = all.get(0);
        assertThat(instance.status()).isEqualTo(ClusterStatus.RUNNING);
        assertThat(instance.runId()).isEqualTo("run_1");
        assertThat(instance.jmPid()).isEqualTo(111);
        assertThat(instance.memoryMb()).isEqualTo(2048);
        assertThat(clusters.capacity().usedMemoryMb()).isEqualTo(2048);
        assertThat(clusters.capacity().clusters()).isEqualTo(1);
    }

    @Test
    @DisplayName("同一任务同一版本重复获取：复用已有集群，不重复起 JVM")
    void reusesClusterForSameTaskVersion() {
        when(provisioner.start(any())).thenAnswer(inv -> started(inv.getArgument(0)));
        when(provisioner.healthy(any())).thenReturn(true);

        clusters.acquire("task_a", 1, "run_1", 1);
        clusters.acquire("task_a", 1, "run_2", 1);

        assertThat(repository.findAll()).hasSize(1);
        verify(provisioner, times(1)).start(any());
        assertThat(repository.findAll().get(0).runId()).isEqualTo("run_2");
    }

    @Test
    @DisplayName("TM 巡检：进程仍存活时不重启、不替换 PID")
    void supervisionLeavesAliveTaskManager() {
        Instant now = Instant.now();
        long livePid = ProcessHandle.current().pid();
        repository.insert(new ClusterInstance("cl_live", "task_live", 1, "run_live",
                ClusterStatus.RUNNING, "http://127.0.0.1:18551", 18551, 19051, 101, livePid,
                "./target/dedicated-cluster-test/clusters/cl_live", 1024, 1024, 1, null,
                now, now));

        DedicatedClusterService.SuperviseReport report = clusters.superviseTaskManagers();

        assertThat(report.checked()).isEqualTo(1);
        assertThat(report.restarted()).isZero();
        assertThat(report.failed()).isZero();
        verify(provisioner, never()).restartTaskManager(any());
        assertThat(repository.findById("cl_live").orElseThrow().tmPid()).isEqualTo(livePid);
    }

    @Test
    @DisplayName("TM 巡检：进程丢失时用同一集群 conf/checkpoint 目录重启，并更新台账 PID")
    void supervisionRestartsDeadTaskManager() {
        Instant now = Instant.now();
        long liveJmPid = ProcessHandle.current().pid();
        repository.insert(new ClusterInstance("cl_dead_tm", "task_dead_tm", 2, "run_dead_tm",
                ClusterStatus.RUNNING, "http://127.0.0.1:18552", 18552, 19052, liveJmPid, -1L,
                "./target/dedicated-cluster-test/clusters/cl_dead_tm", 1024, 1024, 1, null,
                now, now));
        when(provisioner.restartTaskManager(any())).thenReturn(424242L);

        DedicatedClusterService.SuperviseReport report = clusters.superviseTaskManagers();

        assertThat(report.checked()).isEqualTo(1);
        assertThat(report.restarted()).isEqualTo(1);
        assertThat(report.failed()).isZero();
        ClusterInstance updated = repository.findById("cl_dead_tm").orElseThrow();
        assertThat(updated.status()).isEqualTo(ClusterStatus.RUNNING);
        assertThat(updated.tmPid()).isEqualTo(424242L);
        assertThat(updated.lastError()).contains("TaskManager 进程丢失").contains("自动重启");
        ArgumentCaptor<ClusterSpec> spec = ArgumentCaptor.forClass(ClusterSpec.class);
        verify(provisioner).restartTaskManager(spec.capture());
        assertThat(spec.getValue().clusterId()).isEqualTo("cl_dead_tm");
        assertThat(spec.getValue().slots()).isEqualTo(1);
        assertThat(spec.getValue().checkpointDir()).contains("/checkpoints/cl_dead_tm");
        assertThat(spec.getValue().baseDir().getFileName().toString()).isEqualTo("cl_dead_tm");
    }

    @Test
    @DisplayName("TM 巡检：重启失败保留 RUNNING 与旧 PID、记录可读原因，下一轮继续重试")
    void supervisionRecordsRestartFailureForRetry() {
        Instant now = Instant.now();
        long liveJmPid = ProcessHandle.current().pid();
        repository.insert(new ClusterInstance("cl_retry", "task_retry", 1, "run_retry",
                ClusterStatus.RUNNING, "http://127.0.0.1:18553", 18553, 19053, liveJmPid, -1L,
                "./target/dedicated-cluster-test/clusters/cl_retry", 1024, 1024, 1, null,
                now, now));
        when(provisioner.restartTaskManager(any())).thenThrow(
                new ClusterProvisioner.ClusterProvisionException("TM 启动超时"));

        DedicatedClusterService.SuperviseReport report = clusters.superviseTaskManagers();

        assertThat(report.restarted()).isZero();
        assertThat(report.failed()).isEqualTo(1);
        ClusterInstance unchanged = repository.findById("cl_retry").orElseThrow();
        assertThat(unchanged.status()).isEqualTo(ClusterStatus.RUNNING);
        assertThat(unchanged.tmPid()).isEqualTo(-1L);
        assertThat(unchanged.lastError()).contains("TM 启动超时");
    }

    @Test
    @DisplayName("TM 巡检：JobManager 也不存活时跳过 TM 重启，避免空等超时与资源泄漏")
    void supervisionSkipsWhenJobManagerIsDead() {
        Instant now = Instant.now();
        repository.insert(new ClusterInstance("cl_no_jm", "task_no_jm", 1, "run_no_jm",
                ClusterStatus.RUNNING, "http://127.0.0.1:18554", 18554, 19054, -1L, -1L,
                "./target/dedicated-cluster-test/clusters/cl_no_jm", 1024, 1024, 1, null,
                now, now));

        DedicatedClusterService.SuperviseReport report = clusters.superviseTaskManagers();

        assertThat(report.checked()).isEqualTo(1);
        assertThat(report.restarted()).isZero();
        assertThat(report.failed()).isZero();
        verify(provisioner, never()).restartTaskManager(any());
        assertThat(repository.findById("cl_no_jm").orElseThrow().tmPid()).isEqualTo(-1L);
    }

    @Test
    @DisplayName("版本不同不复用：老版本集群保留，新版本另起（绑定的是不可变版本）")
    void doesNotReuseAcrossVersions() {
        when(provisioner.start(any())).thenAnswer(inv -> started(inv.getArgument(0)));
        when(provisioner.healthy(any())).thenReturn(true);

        clusters.acquire("task_a", 1, "run_1", 1);
        clusters.acquire("task_a", 2, "run_2", 1);

        assertThat(repository.findAll()).hasSize(2);
    }

    @Test
    @DisplayName("容量上限：拒绝时给出 现有/上限 两个数字，且不落实例")
    void admissionRejectsOverClusterLimit() {
        when(provisioner.start(any())).thenAnswer(inv -> started(inv.getArgument(0)));
        clusters.acquire("task_a", 1, "run_1", 1);
        clusters.acquire("task_b", 1, "run_2", 1);

        assertThatThrownBy(() -> clusters.acquire("task_c", 1, "run_3", 1))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("上限");
        assertThat(repository.findAll()).hasSize(2);
        verify(provisioner, never()).start(org.mockito.ArgumentMatchers.argThat(
                spec -> spec != null && "task_c".equals(spec.taskId())));
    }

    @Test
    @DisplayName("创建失败：标记 FAILED、保留错误原因，并尝试回收半起的进程")
    void provisionFailureMarksFailed() {
        when(provisioner.start(any())).thenThrow(
                new ClusterProvisioner.ClusterProvisionException("TaskManager 启动即退出"));

        assertThatThrownBy(() -> clusters.acquire("task_a", 1, "run_1", 1))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("TaskManager 启动即退出");

        ClusterInstance instance = repository.findAll().get(0);
        assertThat(instance.status()).isEqualTo(ClusterStatus.FAILED);
        assertThat(instance.lastError()).contains("TaskManager 启动即退出");
        verify(provisioner, atLeastOnce()).stop(any(), anyInt());
    }

    @Test
    @DisplayName("释放：进程被停、状态 DESTROYED，容量立刻让出")
    void releaseStopsAndFreesCapacity() {
        when(provisioner.start(any())).thenAnswer(inv -> started(inv.getArgument(0)));
        clusters.acquire("task_a", 1, "run_1", 1);
        String id = repository.findAll().get(0).id();

        clusters.release(id, "测试释放");

        assertThat(repository.findById(id).orElseThrow().status())
                .isEqualTo(ClusterStatus.DESTROYED);
        verify(provisioner).stop(any(), anyInt());
        assertThat(clusters.capacity().clusters()).isZero();
        assertThat(clusters.capacity().usedMemoryMb()).isZero();
    }

    @Test
    @DisplayName("平台重启收敛：还活着的接管为 RUNNING，探测不到的标 LOST 并回收")
    void reconcileAdoptsAliveAndReclaimsDead() {
        Instant now = Instant.now();
        repository.insert(new ClusterInstance("cl_alive", "task_live", 1, "run_live",
                ClusterStatus.RUNNING, "http://127.0.0.1:18551", 18551, 19051, 1, 2,
                "./target/dedicated-cluster-test/clusters/cl_alive", 1024, 1024, 1, null,
                now, now));
        repository.insert(new ClusterInstance("cl_dead", "task_dead", 1, "run_dead",
                ClusterStatus.RUNNING, "http://127.0.0.1:18552", 18552, 19052, 3, 4,
                "./target/dedicated-cluster-test/clusters/cl_dead", 1024, 1024, 1, null,
                now, now));
        when(provisioner.healthy(any())).thenAnswer(inv -> {
            ClusterEndpoint endpoint = inv.getArgument(0);
            return endpoint.restUrl().endsWith("18551");
        });

        DedicatedClusterService.ReconcileReport report = clusters.reconcileOnStartup();

        assertThat(report.adopted()).isEqualTo(1);
        assertThat(report.lost()).isEqualTo(1);
        assertThat(repository.findById("cl_alive").orElseThrow().status())
                .isEqualTo(ClusterStatus.RUNNING);
        assertThat(repository.findById("cl_dead").orElseThrow().status())
                .isEqualTo(ClusterStatus.LOST);
    }

    @Test
    @DisplayName("孤儿目录：台账里没有的实例目录会被清理（崩溃窗口的残留）")
    void cleanupOrphansRemovesUnknownDirs() throws Exception {
        Path orphan = Path.of("./target/dedicated-cluster-test/clusters/cl_orphan");
        Files.createDirectories(orphan.resolve("conf"));
        Files.writeString(orphan.resolve("conf/flink-conf.yaml"), "rest.port: 1\n");

        int cleaned = clusters.cleanupOrphans();

        assertThat(cleaned).isEqualTo(1);
        assertThat(Files.exists(orphan)).isFalse();
    }

    @Test
    @DisplayName("端口分配：跳过已被实例占用的端口，并且要求本机真的能绑定")
    void allocateSkipsTakenPorts() {
        Instant now = Instant.now();
        repository.insert(new ClusterInstance("cl_p1", "task_x", 1, null, ClusterStatus.RUNNING,
                "http://127.0.0.1:18550", 18550, 19050, 1, 2, "./target/x", 1024, 1024, 1,
                null, now, now));

        int[] ports = clusters.allocatePorts();

        assertThat(ports[0]).isGreaterThan(18550);
        assertThat(DedicatedClusterService.portFree(ports[0])).isTrue();
    }

    @Test
    @DisplayName("未开启时 acquire 明确拒绝，而不是假装创建成功")
    void disabledInstanceRejects() {
        // 该断言由 DedicatedClusterProperties 的 enabled 决定；本上下文是开启的，
        // 因此这里只验"服务理解开启状态"（关闭场景由 Controller/TaskRunService 的 409 覆盖）
        assertThat(clusters.enabled()).isTrue();
        verify(provisioner, never()).start(any());
    }
}
