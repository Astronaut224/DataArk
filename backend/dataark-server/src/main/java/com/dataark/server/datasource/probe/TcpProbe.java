package com.dataark.server.datasource.probe;

import java.io.IOException;

/** TCP 端口可达性探测（独立接口，便于单元测试替换）。 */
public interface TcpProbe {

    void check(String host, int port, int timeoutMs) throws IOException;
}
