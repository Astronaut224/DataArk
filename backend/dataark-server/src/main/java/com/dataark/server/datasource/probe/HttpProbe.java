package com.dataark.server.datasource.probe;

import java.io.IOException;

/** Doris FE HTTP 端口探测（Stream Load 入口可达性）。 */
public interface HttpProbe {

    /** @return HTTP 状态码 */
    int check(String host, int port, String path, int timeoutMs) throws IOException;
}
