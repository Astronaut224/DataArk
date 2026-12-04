package com.dataark.server.datasource.probe;

import com.dataark.server.datasource.DataSourceType;

/**
 * 一次连接测试的目标（含明文密码，仅存在于调用栈内，不落库、不返回、不打印）。
 *
 * @param snapshotLockingNone 是否启用「快照不加锁」（{@code debezium.snapshot.locking.mode=none}）。
 *                            预检据此判断 RELOAD 是否仍为必需权限。
 */
public record ConnectionTarget(
        DataSourceType type,
        String host,
        int port,
        Integer httpPort,
        String database,
        String username,
        String password,
        boolean snapshotLockingNone) {

    /** 兼容不关心加锁策略的调用方（如元数据浏览），默认按「快照加锁」判定。 */
    public ConnectionTarget(
            DataSourceType type,
            String host,
            int port,
            Integer httpPort,
            String database,
            String username,
            String password) {
        this(type, host, port, httpPort, database, username, password, false);
    }

    /** 避免密码出现在任何字符串拼接/日志中。 */
    @Override
    public String toString() {
        return "ConnectionTarget[type=" + type + ", host=" + host + ", port=" + port
                + ", httpPort=" + httpPort + ", database=" + database + ", username=" + username
                + ", snapshotLockingNone=" + snapshotLockingNone + "]";
    }
}
