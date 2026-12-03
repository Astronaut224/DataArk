package com.dataark.engine.pipeline;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Flink CDC 3.7 CLI 参数构造。
 *
 * <p><b>已按真实 CLI 校正</b>：3.7 的 {@code flink-cdc.sh} **没有 {@code -f} 选项**，
 * pipeline YAML 是**位置参数**；提交目标用 {@code -t local|remote|yarn-session|...}，
 * 单机自测可用 {@code --use-mini-cluster}。这些来自实测
 * （{@code flink-cdc.sh --help} 与一次真实提交，见 RUNBOOK §6.5）。
 *
 * <p>只负责拼命令，不负责执行。
 */
public final class FlinkCdcCli {

    /** 默认可执行文件相对路径（$FLINK_CDC_HOME/bin/flink-cdc.sh）。 */
    public static final String DEFAULT_SCRIPT = "bin/flink-cdc.sh";

    public enum Target {
        LOCAL("local"),
        REMOTE("remote"),
        YARN_SESSION("yarn-session"),
        YARN_APPLICATION("yarn-application"),
        KUBERNETES_APPLICATION("kubernetes-application");

        private final String cliValue;

        Target(String cliValue) {
            this.cliValue = cliValue;
        }

        public String cliValue() {
            return cliValue;
        }
    }

    private FlinkCdcCli() {
    }

    /** 使用 FLINK_CDC_HOME 推导可执行文件路径（默认 remote 提交）。 */
    public static List<String> submitCommand(Path flinkCdcHome, Path pipelineFile, Path flinkHome) {
        return submitCommand(flinkCdcHome.resolve(DEFAULT_SCRIPT).toString(), pipelineFile, flinkHome, Target.REMOTE, false);
    }

    /** 完整形式：可执行文件 + pipeline + flink home + 目标 + 是否 mini cluster。 */
    public static List<String> submitCommand(
            String executable, Path pipelineFile, Path flinkHome, Target target, boolean miniCluster) {
        if (executable == null || executable.isBlank()) {
            throw new IllegalArgumentException("FLINK_CDC_HOME 或可执行文件路径不能为空");
        }
        if (pipelineFile == null) {
            throw new IllegalArgumentException("pipeline 文件路径不能为空");
        }
        List<String> command = new ArrayList<>();
        command.add(executable);
        // 3.7 的 pipeline 文件是位置参数，不是 -f
        command.add(pipelineFile.toAbsolutePath().toString());
        if (flinkHome != null) {
            command.add("--flink-home");
            command.add(flinkHome.toAbsolutePath().toString());
        }
        if (miniCluster) {
            command.add("--use-mini-cluster");
        } else if (target != null) {
            command.add("-t");
            command.add(target.cliValue());
        }
        return List.copyOf(command);
    }

    /** 从保存点恢复（T006 使用；本里程碑仅提供参数构造）。 */
    public static void appendSavepoint(List<String> command, String savepointPath) {
        if (savepointPath == null || savepointPath.isBlank()) {
            throw new IllegalArgumentException("savepoint 路径不能为空");
        }
        command.add("-s");
        command.add(savepointPath);
    }
}
