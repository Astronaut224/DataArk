package com.dataark.server.task;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 任务保存策略（`dataark.task.*`）。
 *
 * @param allowSharedWrite 是否允许"同一张目标表被多个任务写重叠的列"。
 *                         <p>{@code true}（默认）：允许，但必须**显式确认**
 *                         （任务上的 {@code sharedTableWriteAcknowledged}），否则保存被拒；
 *                         <p>{@code false}：严格模式，**无论是否确认**都拒绝同表写入重叠，
 *                         等于强制"列级互斥"。切换只需改配置，不用改代码（见 ADR-0047）。
 *                         <p>为什么默认是 true 而不是 false：平台管不到 DBeaver/Kettle/业务代码
 *                         直连写库，硬约束只能约束"通过平台建的任务"；而且存量里已经有
 *                         "全列任务 + 部分列任务"共存的配置，默认严格会让人连改描述都保存不了。
 */
@ConfigurationProperties(prefix = "dataark.task")
public record TaskProperties(Boolean allowSharedWrite) {

    /** 未配置时按允许（但需显式确认）。 */
    public boolean sharedWriteAllowed() {
        return allowSharedWrite == null || allowSharedWrite;
    }
}
