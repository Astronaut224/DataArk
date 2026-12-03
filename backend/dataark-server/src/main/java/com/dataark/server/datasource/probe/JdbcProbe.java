package com.dataark.server.datasource.probe;

import java.sql.SQLException;

/** JDBC 认证 + 最小查询探测（独立接口，便于单元测试替换）。 */
public interface JdbcProbe {

    JdbcProbeResult check(ConnectionTarget target, int connectTimeoutMs, int readTimeoutMs) throws SQLException;
}
