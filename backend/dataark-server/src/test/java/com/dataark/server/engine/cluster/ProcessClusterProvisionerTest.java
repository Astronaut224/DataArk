package com.dataark.server.engine.cluster;

import static org.assertj.core.api.Assertions.assertThat;

import com.dataark.server.config.EngineProperties;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 专属集群配置生成与就绪判定的纯单元测试（不需要真的起 JVM）。
 *
 * <p>要钉住的是四条"写错就静默出错"的生成规则：
 * <ol>
 *   <li>端口/内存/槽位真的写进了该实例的 flink-conf（不是抄共享集群的 8081）；</li>
 *   <li>REST/RPC **只绑 127.0.0.1**（管理端口不外露）；</li>
 *   <li>restart-strategy 必须存在（缺了 TM 挂一次作业永久失败，GL2 实测）；</li>
 *   <li>没配保存点目录时用实例自己的目录，而不是空值（Flink drain 会拒绝）。</li>
 * </ol>
 */
class ProcessClusterProvisionerTest {

    @TempDir
    private Path temp;

    private final ProcessClusterProvisioner provisioner = new ProcessClusterProvisioner(
            new DedicatedClusterProperties(true, 2, 4096, 1024, 1024, 512, 512,
                    18500, 18510, 19000, 19010, 30, 5, 7, "./target/clusters-test"),
            new EngineProperties("/opt/flink-cdc", "/opt/flink", "http://flink-jm:8081",
                    List.of(), List.of(), 60, "file:///tmp/savepoints", 15, 512, 3600,
                    30, true, true, 20, 0, 64, null, null, null, 3));

    private ClusterSpec spec(String savepointDir) {
        return new ClusterSpec("cl_test", "task_1", 3, "run_1", 2, 1024, 1024, 512, 512,
                18500, 19000, Path.of("./target/clusters-test/clusters/cl_test"),
                "file:///tmp/checkpoints/cl_test", savepointDir);
    }

    private ClusterSpec specAt(Path baseDir) {
        return new ClusterSpec("cl_test", "task_1", 3, "run_1", 2, 1024, 1024, 512, 512,
                18500, 19000, baseDir, "file:///tmp/checkpoints/cl_test",
                "file:///tmp/savepoints");
    }

    private static List<String> names(Path dir) throws IOException {
        try (var stream = Files.list(dir)) {
            return stream.map(path -> path.getFileName().toString()).sorted().toList();
        }
    }

    @Test
    @DisplayName("生成的 flink-conf：端口/内存/槽位来自实例规格，且 REST/RPC 只绑本机")
    void confUsesInstanceSpecAndLoopback() {
        String yaml = provisioner.confYaml(spec("file:///tmp/savepoints"));
        assertThat(yaml)
                .contains("rest.port: 18500")
                .contains("jobmanager.rpc.port: 19000")
                .contains("jobmanager.memory.process.size: 1024m")
                .contains("jobmanager.memory.jvm-metaspace.size: 512m")
                .contains("taskmanager.memory.process.size: 1024m")
                .contains("taskmanager.numberOfTaskSlots: 2")
                .contains("state.savepoints.dir: file:///tmp/savepoints")
                .contains("rest.bind-address: 127.0.0.1")
                .contains("jobmanager.bind-host: 127.0.0.1")
                .contains("taskmanager.bind-host: 127.0.0.1");
        assertThat(yaml).doesNotContain("rest.bind-address: 0.0.0.0");
    }

    @Test
    @DisplayName("conf 里不写 checkpoint 间隔（实测对 CDC 作业无效，真实开关是作业级 -D）")
    void confDoesNotFakeCheckpointInterval() {
        String yaml = provisioner.confYaml(spec("file:///tmp/savepoints"));
        assertThat(yaml).doesNotContain("execution.checkpointing.interval");
        // 但 checkpoint 目录必须写在 conf 里（作业级 -D 只负责间隔）
        assertThat(yaml).contains("state.checkpoints.dir: file://");
    }

    @Test
    @DisplayName("必须带重启策略：缺了 TM 挂一次作业就永久失败")
    void confAlwaysHasRestartStrategy() {
        String yaml = provisioner.confYaml(spec("file:///tmp/savepoints"));
        assertThat(yaml).contains("restart-strategy.type: fixed-delay")
                .contains("restart-strategy.fixed-delay.attempts: 10");
    }

    @Test
    @DisplayName("checkpoint 保留数写入专属集群配置；0 表示不覆盖")
    void checkpointsRetainedIsWrittenToClusterConfig() {
        ClusterSpec withRetention = new ClusterSpec("cl_test", "task_1", 3, "run_1", 2,
                1024, 1024, 512, 512, 18500, 19000,
                Path.of("./target/clusters-test/clusters/cl_test"),
                "file:///tmp/checkpoints/cl_test", "file:///tmp/savepoints", 3);
        assertThat(provisioner.confYaml(withRetention))
                .contains("execution.checkpointing.num-retained: 3");
        assertThat(provisioner.confYaml(spec("file:///tmp/savepoints")))
                .doesNotContain("execution.checkpointing.num-retained");
    }

    @Test
    @DisplayName("没配全局保存点目录时回落到实例目录，不能留空")
    void savepointDirFallsBackToInstanceDir() {
        String yaml = provisioner.confYaml(spec(null));
        assertThat(yaml).contains("state.savepoints.dir: file://");
        assertThat(yaml).doesNotContain("state.savepoints.dir: \n");
    }

    @Test
    @DisplayName("/overview 解析：只取需要的两个数字，字段缺失返回 -1（不能当 0）")
    void overviewParsing() {
        String json = "{\"taskmanagers\":1,\"slots-total\":1,\"slots-available\":1}";
        assertThat(ProcessClusterProvisioner.taskManagers(json)).isEqualTo(1);
        assertThat(ProcessClusterProvisioner.slotsAvailable(json)).isEqualTo(1);
        assertThat(ProcessClusterProvisioner.slotsAvailable("{}")).isEqualTo(-1);
        assertThat(ProcessClusterProvisioner.slotsAvailable(null)).isEqualTo(-1);
    }

    @Test
    @DisplayName("SQL 专属集群 lib：链接 Flink 发行包与 mysql/doris 连接器，不修改共享 lib")
    void prepareLibBuildsPrivateClasspath() throws IOException {
        Path flinkHome = temp.resolve("flink");
        Path flinkLib = Files.createDirectories(flinkHome.resolve("lib"));
        Files.writeString(flinkLib.resolve("flink-dist-1.20.1.jar"), "x");
        Files.writeString(flinkLib.resolve("flink-table-runtime-1.20.1.jar"), "x");
        Path cdcHome = temp.resolve("flink-cdc");
        Path cdcLib = Files.createDirectories(cdcHome.resolve("lib"));
        Files.writeString(cdcLib.resolve("flink-cdc-pipeline-connector-mysql-3.7.0.jar"), "x");
        Files.writeString(cdcLib.resolve("flink-cdc-pipeline-connector-doris-3.7.0.jar"), "x");
        Files.writeString(cdcLib.resolve("mysql-connector-j-8.0.33.jar"), "x");
        Files.writeString(cdcLib.resolve("flink-cdc-dist-3.7.0.jar"), "x");

        ProcessClusterProvisioner privateProvisioner = new ProcessClusterProvisioner(
                new DedicatedClusterProperties(true, 2, 4096, 1024, 1024, 512, 512,
                        18500, 18510, 19000, 19010, 30, 5, 7, temp.resolve("state").toString()),
                new EngineProperties(cdcHome.toString(), flinkHome.toString(),
                        "http://flink-jm:8081", List.of(), List.of(), 60,
                        "file:///tmp/savepoints", 15, 512, 3600, 30, true, true, 20, 0, 64,
                        null, null, null, 3));
        ClusterSpec spec = new ClusterSpec("cl_test", "task_1", 3, "run_1", 2, 1024, 1024, 512, 512,
                18500, 19000, temp.resolve("cluster"), "file:///tmp/checkpoints/cl_test",
                "file:///tmp/savepoints", 0, true);

        Path lib = privateProvisioner.prepareLib(spec);

        assertThat(lib).isEqualTo(spec.baseDir().resolve("lib"));
        assertThat(lib.getParent()).isEqualTo(spec.baseDir());
        assertThat(names(lib))
                .containsExactlyInAnyOrder("flink-dist-1.20.1.jar",
                        "flink-table-runtime-1.20.1.jar",
                        "flink-cdc-pipeline-connector-mysql-3.7.0.jar",
                        "flink-cdc-pipeline-connector-doris-3.7.0.jar",
                        "mysql-connector-j-8.0.33.jar");
        assertThat(names(flinkLib)).hasSize(2);
        assertThat(names(cdcLib)).hasSize(4);
    }

    @Test
    @DisplayName("CDC 专属集群 lib 只链接 Flink 自身：connector 必须由作业 user JAR 提供")
    void prepareLibForCdcDoesNotPutConnectorsOnSystemClasspath() throws IOException {
        Path flinkHome = temp.resolve("flink");
        Path flinkLib = Files.createDirectories(flinkHome.resolve("lib"));
        Files.writeString(flinkLib.resolve("flink-dist-1.20.1.jar"), "x");
        Files.writeString(flinkLib.resolve("flink-table-runtime-1.20.1.jar"), "x");
        ProcessClusterProvisioner cdcProvisioner = new ProcessClusterProvisioner(
                new DedicatedClusterProperties(true, 2, 4096, 1024, 1024, 512, 512,
                        18500, 18510, 19000, 19010, 30, 5, 7, temp.resolve("state").toString()),
                new EngineProperties(temp.resolve("no-cdc-home").toString(), flinkHome.toString(),
                        "http://flink-jm:8081", List.of(), List.of(), 60,
                        "file:///tmp/savepoints", 15, 512, 3600, 30, true, true, 20, 0, 64,
                        null, null, null, 3));
        ClusterSpec spec = specAt(temp.resolve("cdc-cluster"));

        Path lib = cdcProvisioner.prepareLib(spec);

        assertThat(names(lib))
                .containsExactlyInAnyOrder("flink-dist-1.20.1.jar",
                        "flink-table-runtime-1.20.1.jar");
    }

    @Test
    @DisplayName("连接器缺失：启动前明确失败，不悄悄起一个跑不了 SQL 的集群")
    void prepareLibRejectsMissingConnectors() throws IOException {
        Path flinkHome = temp.resolve("flink");
        Path flinkLib = Files.createDirectories(flinkHome.resolve("lib"));
        Files.writeString(flinkLib.resolve("flink-dist-1.20.1.jar"), "x");
        Path cdcHome = temp.resolve("flink-cdc");
        Files.createDirectories(cdcHome.resolve("lib"));
        ProcessClusterProvisioner privateProvisioner = new ProcessClusterProvisioner(
                new DedicatedClusterProperties(true, 2, 4096, 1024, 1024, 512, 512,
                        18500, 18510, 19000, 19010, 30, 5, 7, temp.resolve("state").toString()),
                new EngineProperties(cdcHome.toString(), flinkHome.toString(),
                        "http://flink-jm:8081", List.of(), List.of(), 60,
                        "file:///tmp/savepoints", 15, 512, 3600, 30, true, true, 20, 0, 64,
                        null, null, null, 3));

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> privateProvisioner.prepareLib(new ClusterSpec(
                                "cl_test", "task_1", 3, "run_1", 2, 1024, 1024, 512, 512,
                                18500, 19000, temp.resolve("missing"),
                                "file:///tmp/checkpoints/cl_test", "file:///tmp/savepoints",
                                0, true)))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Flink CDC lib 缺少 mysql/doris connector");
    }
}
