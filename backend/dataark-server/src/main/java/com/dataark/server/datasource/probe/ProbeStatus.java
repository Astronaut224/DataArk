package com.dataark.server.datasource.probe;

/**
 * 单个探测步骤的结论。
 *
 * <p>{@code WARN} 是「连得上，但按当前配置用不起来」——例如账号缺 {@code REPLICATION CLIENT}、
 * 源库没开 {@code log_bin}。它刻意不等同于 {@code FAIL}：
 * <ul>
 *   <li>{@code FAIL} 表示连接本身不可用（TCP/JDBC/HTTP 不通），会继续把后续步骤标 SKIPPED；</li>
 *   <li>{@code WARN} 表示连接可用、但 CDC 前置条件不满足，**不短路**后续步骤，
 *       也不把数据源状态打成 DOWN（连得上就是连得上，缺权限是另一个维度的问题）。</li>
 * </ul>
 */
public enum ProbeStatus {
    PASS,
    WARN,
    FAIL,
    SKIPPED
}
