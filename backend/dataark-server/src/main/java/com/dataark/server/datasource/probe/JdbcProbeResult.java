package com.dataark.server.datasource.probe;

/**
 * JDBC 探测成功后的服务端信息。
 *
 * @param productName   数据库产品名（MySQL / Doris）
 * @param productVersion 数据库版本
 */
public record JdbcProbeResult(String productName, String productVersion) {
}
