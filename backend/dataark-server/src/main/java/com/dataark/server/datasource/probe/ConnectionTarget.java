package com.dataark.server.datasource.probe;

import com.dataark.server.datasource.DataSourceType;

/**
 * 一次连接测试的目标（含明文密码，仅存在于调用栈内，不落库、不返回、不打印）。
 */
public record ConnectionTarget(
        DataSourceType type,
        String host,
        int port,
        Integer httpPort,
        String database,
        String username,
        String password) {

    /** 避免密码出现在任何字符串拼接/日志中。 */
    @Override
    public String toString() {
        return "ConnectionTarget[type=" + type + ", host=" + host + ", port=" + port
                + ", httpPort=" + httpPort + ", database=" + database + ", username=" + username + "]";
    }
}
