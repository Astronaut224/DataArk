package com.dataark.server.datasource.probe;

/** 连接测试编排入口。 */
public interface ConnectionTestService {

    ConnectionTestResult test(ConnectionTarget target);
}
