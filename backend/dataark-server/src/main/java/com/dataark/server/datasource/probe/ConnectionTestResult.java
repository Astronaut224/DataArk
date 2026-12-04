package com.dataark.server.datasource.probe;

import java.time.Instant;
import java.util.List;

/**
 * 连接测试结果。
 *
 * @param success       连接是否可用（TCP / JDBC / Doris FE HTTP 全通过）。
 *                      <b>不含</b> CDC 前置条件：缺复制权限的库依然"连得上"，
 *                      那是 {@code WARN} 步骤与 {@link #cdcReadiness} 表达的事，
 *                      不能把可用库打成 DOWN。
 * @param summary       一句话结论
 * @param serverVersion 数据库版本（JDBC 步骤成功时可获得）
 * @param steps         分级步骤明细，UI 按步骤展示定位失败点
 * @param checkedAt     测试时间
 * @param cdcReadiness  MySQL 的 CDC 就绪报告（权限 + binlog 配置）；非 MySQL 为 {@code null}
 */
public record ConnectionTestResult(
        boolean success,
        String summary,
        String serverVersion,
        List<ProbeStep> steps,
        Instant checkedAt,
        CdcReadiness cdcReadiness) {

    /** 兼容非 MySQL 场景与历史调用方。 */
    public ConnectionTestResult(
            boolean success, String summary, String serverVersion, List<ProbeStep> steps, Instant checkedAt) {
        this(success, summary, serverVersion, steps, checkedAt, null);
    }
}
