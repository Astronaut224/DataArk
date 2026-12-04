package com.dataark.server.datasource.probe;

/**
 * JDBC 探测成功后的服务端信息。
 *
 * @param productName    数据库产品名（MySQL / Doris）
 * @param productVersion 数据库版本
 * @param facts          MySQL 源库的事实快照（授权、binlog 变量、实测能力）；
 *                      其它类型或采集失败时为 {@link ServerFacts#empty()}
 */
public record JdbcProbeResult(String productName, String productVersion, ServerFacts facts) {

    public JdbcProbeResult {
        facts = facts == null ? ServerFacts.empty() : facts;
    }

    /** 兼容只关心版本的调用方/测试。 */
    public JdbcProbeResult(String productName, String productVersion) {
        this(productName, productVersion, ServerFacts.empty());
    }
}
