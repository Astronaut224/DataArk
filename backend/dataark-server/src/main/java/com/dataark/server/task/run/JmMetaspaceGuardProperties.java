package com.dataark.server.task.run;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * S1 安全网：JobManager Metaspace 余量准入（**不是 S1 的修复**）。
 *
 * <p><b>为什么需要它</b>：S1 的泄漏是"每提交一次 JM 残留一个用户代码类加载器，约 +18MB 且 GC 回收不掉"。
 * 在根因修好之前，最糟的结局不是"新提交失败"，而是 **JM 抛 OOM 把正在跑的作业一起带走**——
 * 那会连带杀掉已经在正常同步的任务，并且留下状态不一致。
 *
 * <p>所以这里做的是**失败隔离**：余量不足时**拒绝新提交**（带具体数字），
 * 而不是让 JVM 在任意时刻崩掉。它把"不可控的崩溃"换成"可控的拒绝"。
 *
 * <p><b>必须说清楚的三件事</b>：
 * <ol>
 *   <li>它 <b>不修复</b> 泄漏——累计提交次数用完余量后，仍然需要重启 JM 或采用架构级方案；</li>
 *   <li>默认 <b>关闭</b>（{@code 0}），因为需要先确认目标环境的 Metaspace 上限配置；</li>
 *   <li>取不到指标时<b>不拦</b>（按"不评估"处理）——用取不到就拒绝会让一次 REST 抖动停掉整条流水线。</li>
 * </ol>
 *
 * @param minHeadroomMb 要求的最小余量（MiB）；{@code 0} = 不启用
 */
@ConfigurationProperties(prefix = "dataark.engine")
public record JmMetaspaceGuardProperties(Long minJmMetaspaceHeadroomMb) {

    /** 默认 0：不启用。启用与否必须在部署时显式决定。 */
    public long minHeadroomMb() {
        return minJmMetaspaceHeadroomMb == null ? 0 : Math.max(0, minJmMetaspaceHeadroomMb);
    }

    public boolean enabled() {
        return minHeadroomMb() > 0;
    }
}
