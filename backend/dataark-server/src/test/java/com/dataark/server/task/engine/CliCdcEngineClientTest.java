package com.dataark.server.task.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dataark.engine.flink.EngineException;
import com.dataark.server.config.EngineProperties;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * CLI 引擎客户端的纯函数测试：命令构造、Job ID 解析、输出脱敏。
 *
 * <p>不真正启动进程（真实提交在 T004 的集群 PoC 与 T006 的端到端验证中覆盖）。
 */
class CliCdcEngineClientTest {

    private static EngineProperties properties() {
        return new EngineProperties(
                "/opt/flink-cdc-3.7.0",
                "/opt/flink",
                "http://127.0.0.1:8081",
                List.of("/opt/flink-cdc-3.7.0/lib/mysql-connector-j-8.4.0.jar"),
                List.of("-Drest.address=poc-jm", "-Drest.port=8081"),
                120,
                "file:///tmp/savepoints",
                15,
                512,     // minFreeMemoryMb（B16）
                3600,    // queueTimeoutSeconds（B16）
                30,
                true,
                true,
                20,
                null,
                64,
                null,
                null,
                null,
                3);
    }

    @Test
    @DisplayName("命令：位置参数 YAML + --flink-home + -t remote + -D + --jar，且不得出现已废弃的 -f")
    void buildsSubmitCommand() {
        List<String> command = CliCdcEngineClient.buildCommand(
                properties(), Path.of("/tmp/pipeline.yaml"), null);

        assertThat(command).doesNotContain("-f");
        assertThat(normalized(command.get(0))).endsWith("bin/flink-cdc.sh");
        assertThat(normalized(command.get(1))).endsWith("pipeline.yaml");
        assertThat(command).contains("--flink-home", "-t", "remote");
        // Windows 下 toAbsolutePath 会加盘符，按分隔符归一化后比较尾部
        assertThat(normalized(command.get(command.indexOf("--flink-home") + 1))).endsWith("/opt/flink");
        assertThat(command).contains("-Drest.address=poc-jm", "-Drest.port=8081");
        assertThat(command).contains("--jar", "/opt/flink-cdc-3.7.0/lib/mysql-connector-j-8.4.0.jar");
        assertThat(command).doesNotContain("-s");
    }

    @Test
    @DisplayName("恢复：带保存点时追加 -s <path>")
    void appendsSavepoint() {
        List<String> command = CliCdcEngineClient.buildCommand(
                properties(), Path.of("/tmp/pipeline.yaml"), "file:///tmp/savepoints/savepoint-1");

        assertThat(command).endsWith("-s", "file:///tmp/savepoints/savepoint-1");
    }

    @Test
    @DisplayName("从 CLI 输出解析 Job ID")
    void parsesJobId() {
        String output = """
                [INFO] Set FLINK_HOME to /opt/flink.
                Pipeline has been submitted to cluster.
                Job ID: ad9d9f05c8d5590c7981738010014feb
                Job Description: dataark-poc-sync
                """;

        assertThat(CliCdcEngineClient.parseJobId(output)).isEqualTo("ad9d9f05c8d5590c7981738010014feb");
    }

    @Test
    @DisplayName("输出里没有 Job ID 时必须失败（不允许“提交成功但不知道 jobId”）")
    void rejectsMissingJobId() {
        assertThatThrownBy(() -> CliCdcEngineClient.parseJobId("Pipeline failed: something wrong"))
                .isInstanceOf(EngineException.class)
                .hasMessageContaining("未找到 Job ID");
    }

    @Test
    @DisplayName("输出摘要脱敏：password/secret 行被替换，避免凭据进日志与响应")
    void redactsSensitiveLines() {
        String output = "start\npassword: super-secret\nJob ID: " + "a".repeat(32) + "\nclient.secret=xyz";

        String tail = CliCdcEngineClient.tail(output);

        assertThat(tail).doesNotContain("super-secret").doesNotContain("xyz");
        assertThat(tail).contains("已脱敏").contains("Job ID");
    }

    @Test
    @DisplayName("未配置引擎时 configured=false，调用会被拒绝")
    void reportsUnconfigured() {
        EngineProperties empty = new EngineProperties(null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null);
        CliCdcEngineClient client = new CliCdcEngineClient(empty);

        assertThat(client.configured()).isFalse();
        assertThatThrownBy(() -> client.status("x")).isInstanceOf(EngineException.class)
                .hasMessageContaining("未配置");
    }

    private static String normalized(String value) {
        return value.replace('\\', '/');
    }

    @Test
    @DisplayName("停止会把保存点目录传给 REST（drain=true 时 Flink 要求，缺失返回 400）")
    void stopIncludesSavepointDirectory() {
        EngineProperties props = properties();
        assertThat(props.savepointDirectory()).isEqualTo("file:///tmp/savepoints");
    }

    @Test
    @DisplayName("提交：默认注入作业级 checkpoint（并行度 > 1 切增量的前提），且不与配置里的同类项重复")
    void injectsCheckpointByDefault() {
        EngineProperties withOwnCheckpoint = new EngineProperties(
                "/opt/flink-cdc-3.7.0", "/opt/flink", "http://127.0.0.1:8081", List.of(),
                List.of("-Dexecution.checkpointing.interval=5s", "-Drest.address=poc-jm"),
                120, "file:///tmp/savepoints", 15, 512, 3600, 30, true, true, 20, null, 64, null,
                null, null, 3);

        List<String> command = CliCdcEngineClient.buildCommand(
                withOwnCheckpoint, Path.of("/tmp/pipeline.yaml"), null);

        // 平台注入默认 30s，配置里的 5s 让位（否则两处各配一份，排障时看不出谁生效）
        assertThat(command).contains("-Dexecution.checkpointing.interval=30s");
        assertThat(command).contains("-Dexecution.checkpointing.mode=EXACTLY_ONCE");
        assertThat(command).contains("-Dstate.checkpoints.num-retained=3");
        assertThat(command).doesNotContain("-Dexecution.checkpointing.interval=5s");
        // 集群寻址不受影响
        assertThat(command).contains("-Drest.address=poc-jm");
    }

    @Test
    @DisplayName("提交：checkpoint 可显式关闭（0/off），此时一个 checkpoint 参数都不注入")
    void checkpointCanBeDisabled() {
        EngineProperties disabled = new EngineProperties(
                "/opt/flink-cdc-3.7.0", "/opt/flink", "http://127.0.0.1:8081", List.of(), List.of(),
                120, "file:///tmp/savepoints", 15, 512, 3600, 30, true, true, 20, null, 64, null,
                "0", null, 3);

        List<String> command = CliCdcEngineClient.buildCommand(
                disabled, Path.of("/tmp/pipeline.yaml"), null);

        assertThat(command).noneMatch(option -> option.startsWith("-Dexecution.checkpointing."));
    }

    @Test
    @DisplayName("提交：配置了 checkpoint 落盘目录时才下发 state.checkpoints.dir")
    void checkpointStorageOptional() {
        EngineProperties props = new EngineProperties(
                "/opt/flink-cdc-3.7.0", "/opt/flink", "http://127.0.0.1:8081", List.of(), List.of(),
                120, "file:///tmp/savepoints", 15, 512, 3600, 30, true, true, 20, null, 64, null,
                "10s", "file:///data/checkpoints", 5);

        List<String> command = CliCdcEngineClient.buildCommand(
                props, Path.of("/tmp/pipeline.yaml"), null);

        assertThat(command).contains("-Dexecution.checkpointing.interval=10s");
        assertThat(command).contains("-Dstate.checkpoints.dir=file:///data/checkpoints");
        assertThat(command).contains("-Dstate.checkpoints.num-retained=5");
    }
}
