package com.dataark.server.datasource.probe;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import org.springframework.stereotype.Component;

/** 默认 TCP 探测：只做建连与关闭，不发任何业务数据。 */
@Component
public class SocketTcpProbe implements TcpProbe {

    @Override
    public void check(String host, int port, int timeoutMs) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), timeoutMs);
        }
    }
}
