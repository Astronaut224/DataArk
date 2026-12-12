package com.dataark.server.engine.cluster;

/**
 * 一个 Flink 集群的可达端点。
 *
 * <p>共享集群用 {@code dataark.engine.flink-rest-url} 配置；专属集群由平台创建后回填。
 * 提交与状态查询都按这个端点走 —— 专属集群的作业**不能**发到共享集群的 REST 上去查，
 * 否则会得到 404，看起来像"作业消失了"。
 *
 * @param restUrl    Flink REST 基地址（如 {@code http://127.0.0.1:18500}）
 * @param rpcAddress JobManager RPC 地址（CLI 提交用 {@code -Djobmanager.rpc.address}）
 * @param restPort   REST 端口（CLI 提交用 {@code -Drest.port}）
 */
public record ClusterEndpoint(String restUrl, String rpcAddress, int restPort) {

    /** 从 REST URL 推导（仅用于回填已持久化的端点）。 */
    public static ClusterEndpoint fromRestUrl(String restUrl, String rpcAddress, int restPort) {
        return new ClusterEndpoint(restUrl, rpcAddress, restPort);
    }

    /** 端点是否可视为"本机"：专属集群固定绑 127.0.0.1，避免把管理端口暴露到网卡。 */
    public boolean loopback() {
        return restUrl != null && (restUrl.contains("127.0.0.1") || restUrl.contains("localhost"));
    }
}
