package com.dataark.server.datasource.probe;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import org.springframework.stereotype.Component;

/** 默认 HTTP 探测：GET 固定路径，不跟随重定向（避免被引导到其它内网地址）。 */
@Component
public class HttpUrlConnectionProbe implements HttpProbe {

    @Override
    public int check(String host, int port, String path, int timeoutMs) throws IOException {
        URL url = URI.create("http://" + host + ":" + port + path).toURL();
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        try {
            connection.setRequestMethod("GET");
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(timeoutMs);
            connection.setReadTimeout(timeoutMs);
            connection.setRequestProperty("Accept", "application/json");
            return connection.getResponseCode();
        } finally {
            connection.disconnect();
        }
    }
}
