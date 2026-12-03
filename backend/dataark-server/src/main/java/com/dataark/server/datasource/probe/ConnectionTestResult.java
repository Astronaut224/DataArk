package com.dataark.server.datasource.probe;

import java.time.Instant;
import java.util.List;

/**
 * 连接测试结果。
 *
 * @param success       所有必需步骤是否通过
 * @param summary       一句话结论
 * @param serverVersion 数据库版本（JDBC 步骤成功时可获得）
 * @param steps         分级步骤明细，UI 按步骤展示定位失败点
 * @param checkedAt     测试时间
 */
public record ConnectionTestResult(
        boolean success, String summary, String serverVersion, List<ProbeStep> steps, Instant checkedAt) {
}
