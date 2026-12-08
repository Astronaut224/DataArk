package com.dataark.server.recovery;

import java.time.Instant;
import java.util.List;

/**
 * 一个「作业被 Flink 弄丢、可以恢复」的候选（ADR-0057 / B69 第一块）。
 *
 * <p>这个对象只描述**事实与建议**，不代表已经提交任何作业。真正的提交在 A2 的恢复会话里，
 * 且必须由人确认一次（ADR-0057 决策 1、2）。
 *
 * @param taskId           任务 id
 * @param taskName         任务名（给人看的）
 * @param lostRunId        丢失的那条 run
 * @param lostAt           判定丢失的时刻
 * @param lostFromStatus   丢失前的状态；候选里恒为 {@code RUNNING}（其余状态不进候选）
 * @param lostTaskVersion  丢失时运行的版本
 * @param currentVersion   任务当前版本（恢复会按当前版本提交）
 * @param versionChanged   两者不一致时为 true——界面必须显式提示，不能静默按新版本提交
 * @param source           恢复源：{@code CHECKPOINT} / {@code SAVEPOINT} / {@code NONE}
 * @param sourcePath       恢复源路径；{@code NONE} 时为 null
 * @param recommendedAction 建议动作：{@code RESUME_FROM_SOURCE}（可从状态恢复）/
 *                         {@code NEED_DECISION}（只能全量重扫，必须由人决定）
 * @param notes            需要人看见的补充说明（版本差异、代价、路径解析方等）
 */
public record RecoveryCandidate(
        String taskId,
        String taskName,
        String lostRunId,
        Instant lostAt,
        String lostFromStatus,
        int lostTaskVersion,
        int currentVersion,
        boolean versionChanged,
        String source,
        String sourcePath,
        String recommendedAction,
        List<String> notes) {

    /** 恢复源。 */
    public static final String SOURCE_CHECKPOINT = "CHECKPOINT";
    public static final String SOURCE_SAVEPOINT = "SAVEPOINT";
    public static final String SOURCE_NONE = "NONE";

    /** 建议动作。 */
    public static final String ACTION_RESUME = "RESUME_FROM_SOURCE";
    public static final String ACTION_NEED_DECISION = "NEED_DECISION";
}
