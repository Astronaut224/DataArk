package com.dataark.server.task.run;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Flink 状态映射单元测试。
 *
 * <p>重点保护 STOPPING 语义：发出停止请求后，Flink 仍可能短暂报 RUNNING，
 * 若被覆盖会丢掉「停止意图」，最终把 STOPPED 记成 FINISHED（T006 端到端实测发现）。
 */
class RunStatusMappingTest {

    @Test
    @DisplayName("停止中 + Flink RUNNING：保持 STOPPING（不能被覆盖）")
    void keepsStoppingWhileClusterStillRunning() {
        assertThat(TaskRunService.map("RUNNING", RunStatus.STOPPING)).isEqualTo(RunStatus.STOPPING);
        assertThat(TaskRunService.map("RESTARTING", RunStatus.STOPPING)).isEqualTo(RunStatus.STOPPING);
    }

    @Test
    @DisplayName("停止中 + Flink FINISHED：收敛为 STOPPED")
    void stoppingBecomesStopped() {
        assertThat(TaskRunService.map("FINISHED", RunStatus.STOPPING)).isEqualTo(RunStatus.STOPPED);
    }

    @Test
    @DisplayName("未发停止时的 FINISHED 才是 FINISHED")
    void naturalFinishStaysFinished() {
        assertThat(TaskRunService.map("FINISHED", RunStatus.RUNNING)).isEqualTo(RunStatus.FINISHED);
    }

    @Test
    @DisplayName("取消与失败各自收敛")
    void cancelledAndFailed() {
        assertThat(TaskRunService.map("CANCELED", RunStatus.STOPPING)).isEqualTo(RunStatus.CANCELED);
        assertThat(TaskRunService.map("CANCELLING", RunStatus.RUNNING)).isEqualTo(RunStatus.STOPPING);
        assertThat(TaskRunService.map("FAILED", RunStatus.RUNNING)).isEqualTo(RunStatus.FAILED);
    }

    @Test
    @DisplayName("Flink RESTARTING 仍记作 RUNNING（原始状态另存 flink_state，供页面标「重启中」）")
    void restartingMapsToRunningButKeepsRawState() {
        assertThat(TaskRunService.map("RESTARTING", RunStatus.RUNNING)).isEqualTo(RunStatus.RUNNING);
    }

    @Test
    @DisplayName("启动阶段各种状态都算 RUNNING")
    void startupStatesMapToRunning() {
        for (String state : new String[] {"CREATED", "INITIALIZING", "RUNNING", "RECONCILING"}) {
            assertThat(TaskRunService.map(state, RunStatus.RUNNING)).isEqualTo(RunStatus.RUNNING);
        }
    }

    @Test
    @DisplayName("未知状态保持原值，不猜测")
    void unknownKeepsCurrent() {
        assertThat(TaskRunService.map("SOMETHING_NEW", RunStatus.RUNNING)).isEqualTo(RunStatus.RUNNING);
    }
}
