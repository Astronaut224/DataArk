package com.dataark.server.recovery;

import static org.assertj.core.api.Assertions.assertThat;

import com.dataark.server.task.run.RunLostRepository;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 恢复源判定的纯函数测试（ADR-0057 决策 2）。
 *
 * <p>为什么要单测：三级优先级、「未知按无处理」、版本差异提示这三条都是**策略**，
 * 不是 IO。放进集成测试里只能靠造数据间接验证，改坏了也不一定报错。
 */
class RecoverySourceChoiceTest {

    private static final Instant LOST_AT = Instant.parse("2026-12-08T05:00:00Z");

    @Test
    @DisplayName("checkpoint 与保存点都有时，优先 checkpoint（少重放）")
    void prefersCheckpointOverSavepoint() {
        RecoveryService.Choice choice = RecoveryService.chooseSource(
                row(3, 3, "file:///data/dataark/checkpoints/job-1/chk-42",
                        "hdfs://nn:8020/flink/savepoint-1"));

        assertThat(choice.source()).isEqualTo(RecoveryCandidate.SOURCE_CHECKPOINT);
        assertThat(choice.path()).isEqualTo("file:///data/dataark/checkpoints/job-1/chk-42");
        assertThat(choice.action()).isEqualTo(RecoveryCandidate.ACTION_RESUME);
    }

    @Test
    @DisplayName("只有保存点时用保存点")
    void fallsBackToSavepoint() {
        RecoveryService.Choice choice = RecoveryService.chooseSource(
                row(3, 3, null, "hdfs://nn:8020/flink/savepoint-1"));

        assertThat(choice.source()).isEqualTo(RecoveryCandidate.SOURCE_SAVEPOINT);
        assertThat(choice.path()).isEqualTo("hdfs://nn:8020/flink/savepoint-1");
        assertThat(choice.action()).isEqualTo(RecoveryCandidate.ACTION_RESUME);
    }

    @Test
    @DisplayName("都没有 → NONE + 需要人决定（平台不替人决定全量重扫）")
    void reportsNoneWithoutDeciding() {
        RecoveryService.Choice choice = RecoveryService.chooseSource(row(3, 3, null, null));

        assertThat(choice.source()).isEqualTo(RecoveryCandidate.SOURCE_NONE);
        assertThat(choice.path()).isNull();
        assertThat(choice.action()).isEqualTo(RecoveryCandidate.ACTION_NEED_DECISION);

        RecoveryCandidate candidate = RecoveryService.toCandidate(row(3, 3, null, null));
        assertThat(candidate.notes())
                .anySatisfy(note -> assertThat(note).contains("全量重扫").contains("需要你确认"));
    }

    @Test
    @DisplayName("空白路径按「没有」处理，不能当成可用恢复源")
    void treatsBlankPathAsAbsent() {
        RecoveryService.Choice choice = RecoveryService.chooseSource(row(3, 3, "   ", "  "));

        assertThat(choice.source()).isEqualTo(RecoveryCandidate.SOURCE_NONE);
    }

    @Test
    @DisplayName("丢失版本与当前版本不一致时必须显式提示（不能静默按新版本提交）")
    void flagsVersionDrift() {
        RecoveryCandidate candidate = RecoveryService.toCandidate(
                row(3, 5, "s3://bucket/chk-9", null));

        assertThat(candidate.versionChanged()).isTrue();
        assertThat(candidate.lostTaskVersion()).isEqualTo(3);
        assertThat(candidate.currentVersion()).isEqualTo(5);
        assertThat(candidate.notes())
                .anySatisfy(note -> assertThat(note).contains("v3").contains("v5"));
    }

    @Test
    @DisplayName("版本一致时不产生版本提示（避免噪音掩盖真问题）")
    void noVersionNoteWhenUnchanged() {
        RecoveryCandidate candidate = RecoveryService.toCandidate(row(3, 3, "s3://bucket/chk-9", null));

        assertThat(candidate.versionChanged()).isFalse();
        assertThat(candidate.notes()).noneSatisfy(note -> assertThat(note).contains("丢失时是 v"));
    }

    private static RunLostRepository.LostRow row(int lostVersion, int currentVersion,
                                                 String checkpointPath, String savepointPath) {
        return new RunLostRepository.LostRow(
                "run_lost_1", "task_1", "订单同步", "RUNNING", LOST_AT,
                lostVersion, currentVersion, checkpointPath, savepointPath);
    }
}
