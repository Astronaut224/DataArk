package com.dataark.engine.pipeline;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class FlinkCdcCliTest {

    private static String normalized(String value) {
        return value.replace('\\', '/');
    }

    @Test
    @DisplayName("remote 提交：pipeline 是位置参数，带 --flink-home 与 -t remote，且不含已废弃的 -f")
    void buildsRemoteCommand() {
        List<String> command = FlinkCdcCli.submitCommand(
                "/opt/flink-cdc-3.7.0/bin/flink-cdc.sh",
                Path.of("pipeline.yaml"),
                Path.of("/opt/flink"),
                FlinkCdcCli.Target.REMOTE,
                false);

        assertThat(command).hasSize(6);
        assertThat(normalized(command.get(0))).endsWith("bin/flink-cdc.sh");
        // 3.7 的 CLI 不认 -f，pipeline 必须是位置参数（防止回归）
        assertThat(command).doesNotContain("-f");
        assertThat(normalized(command.get(1))).endsWith("pipeline.yaml");
        assertThat(command.get(2)).isEqualTo("--flink-home");
        assertThat(normalized(command.get(3))).endsWith("/opt/flink");
        assertThat(command.get(4)).isEqualTo("-t");
        assertThat(command.get(5)).isEqualTo("remote");
    }

    @Test
    @DisplayName("local/mini cluster：使用 --use-mini-cluster 而不是 -t local")
    void buildsMiniClusterCommand() {
        List<String> command = FlinkCdcCli.submitCommand(
                "flink-cdc.sh", Path.of("p.yaml"), Path.of("/opt/flink"), FlinkCdcCli.Target.LOCAL, true);

        assertThat(command).contains("--use-mini-cluster");
        assertThat(command).doesNotContain("-t");
    }

    @Test
    @DisplayName("由 FLINK_CDC_HOME 推导脚本路径（默认 remote）")
    void buildsCommandFromHome() {
        List<String> command = FlinkCdcCli.submitCommand(
                Path.of("/opt/flink-cdc-3.7.0"), Path.of("pipeline.yaml"), Path.of("/opt/flink"));

        assertThat(normalized(command.get(0))).endsWith("bin/flink-cdc.sh");
        assertThat(command).doesNotContain("-f");
        assertThat(command).endsWith("-t", "remote");
    }

    @Test
    @DisplayName("从保存点恢复时追加 -s")
    void appendsSavepoint() {
        List<String> command = new ArrayList<>(FlinkCdcCli.submitCommand(
                "flink-cdc.sh", Path.of("p.yaml"), Path.of("/opt/flink"), FlinkCdcCli.Target.REMOTE, false));

        FlinkCdcCli.appendSavepoint(command, "hdfs:///flink/savepoint-1537");

        assertThat(command).endsWith("-s", "hdfs:///flink/savepoint-1537");
    }

    @Test
    @DisplayName("缺少可执行文件或 pipeline 文件时立即失败")
    void rejectsMissingInputs() {
        assertThatThrownBy(() -> FlinkCdcCli.submitCommand(" ", Path.of("p.yaml"), null,
                FlinkCdcCli.Target.REMOTE, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不能为空");
        assertThatThrownBy(() -> FlinkCdcCli.submitCommand("flink-cdc.sh", null, null,
                FlinkCdcCli.Target.REMOTE, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("pipeline");
        assertThatThrownBy(() -> FlinkCdcCli.appendSavepoint(new ArrayList<>(), " "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("savepoint");
    }
}
