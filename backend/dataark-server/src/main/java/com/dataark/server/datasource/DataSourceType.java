package com.dataark.server.datasource;

/**
 * 数据源类型。
 *
 * <p>MySQL 与 Doris 的差异不在 JDBC 协议（Doris FE 查询端口同样使用 MySQL 协议），
 * 而在于更严格的检查项：Doris 还需要检查 FE HTTP 端口（Stream Load 入口）。
 */
public enum DataSourceType {
    MYSQL(3306, false),
    DORIS(9030, true);

    private final int jdbcPort;
    private final boolean requiresHttpPort;

    DataSourceType(int jdbcPort, boolean requiresHttpPort) {
        this.jdbcPort = jdbcPort;
        this.requiresHttpPort = requiresHttpPort;
    }

    /** 默认 JDBC 端口：MySQL 3306，Doris FE 查询端口 9030。 */
    public int jdbcPort() {
        return jdbcPort;
    }

    /** 是否必须配置 HTTP 端口（Doris FE 8030）。 */
    public boolean requiresHttpPort() {
        return requiresHttpPort;
    }
}
