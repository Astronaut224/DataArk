package com.dataark.server.datasource.probe;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 连接探测超时与 JDBC 安全开关。
 *
 * @param connectTimeoutMs            TCP 与 JDBC 建连超时
 * @param readTimeoutMs               JDBC 查询超时
 * @param httpTimeoutMs               Doris FE HTTP 探测超时
 * @param allowPublicKeyRetrieval     MySQL caching_sha2_password 在非 TLS 连接下需要取服务端公钥；
 *                                    默认开启以兼容常见内网实例，TLS 可用时应关闭（见 ADR-0004）
 */
@ConfigurationProperties(prefix = "dataark.probe")
public record ProbeProperties(
        Integer connectTimeoutMs, Integer readTimeoutMs, Integer httpTimeoutMs, Boolean allowPublicKeyRetrieval) {

    public ProbeProperties {
        connectTimeoutMs = connectTimeoutMs == null || connectTimeoutMs <= 0 ? 3000 : connectTimeoutMs;
        readTimeoutMs = readTimeoutMs == null || readTimeoutMs <= 0 ? 5000 : readTimeoutMs;
        httpTimeoutMs = httpTimeoutMs == null || httpTimeoutMs <= 0 ? 3000 : httpTimeoutMs;
        allowPublicKeyRetrieval = allowPublicKeyRetrieval == null || allowPublicKeyRetrieval;
    }
}
