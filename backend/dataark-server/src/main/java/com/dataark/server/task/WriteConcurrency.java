package com.dataark.server.task;

import com.dataark.server.task.spec.TaskSpecDocument;

/**
 * 写入并发策略（B07）。
 *
 * <p>同一个任务有两类写入源：
 * <ul>
 *   <li><b>实时同步</b>（Flink CDC 作业，持续写）；</li>
 *   <li><b>历史补数</b>（Stream Load，成批写历史区间）。</li>
 * </ul>
 *
 * <p>两者写同一张 Doris 表时，结果取决于表是否配置 sequence 列（实测见 ADR-0013）：
 * <ul>
 *   <li><b>没有 sequence 列</b>：按到达顺序覆盖——补数写入的旧值可能盖掉实时的新值，反之亦然，
 *       最终数据「看谁后到」，核对表现为随机差异；</li>
 *   <li><b>有 sequence 列</b>：Doris 比较该列，只保留较大值——两个写入源并发也收敛到正确版本。</li>
 * </ul>
 *
 * <p>因此策略是：<b>有 sequence 保护才允许并发，否则直接拒绝并给出可执行的下一步</b>，
 * 而不是让用户以为「跑完了没事」。
 */
public final class WriteConcurrency {

    private WriteConcurrency() {
    }

    /** 任务是否已启用 sequence 保护（配置了 sequence 列即视为受保护）。 */
    public static boolean protectedBySequence(TaskSpecDocument document) {
        return document != null
                && document.sequenceColumn() != null
                && !document.sequenceColumn().isBlank();
    }

    /** 补数与实时并发时的提示文案（拒绝时使用，必须包含可执行的下一步）。 */
    public static String blockedMessage(String otherSide) {
        return "该任务" + otherSide + "，而补数与实时同步并发写同一张表会按到达顺序互相覆盖（见 ADR-0013）：\n"
                + "1) 先等它结束或停止它，再执行本操作；或\n"
                + "2) 为该任务配置 sequence 列（目标表中的单调版本列），配置后两个写入源并发也会收敛到较新版本。";
    }
}
