package com.dataark.server.backfill.load;

import java.net.URI;
import java.util.List;

/**
 * Doris Stream Load 客户端。
 *
 * <p>抽象接口便于服务层测试（注入假实现），生产实现见 {@link HttpDorisStreamLoadClient}。
 */
public interface DorisStreamLoadClient {

    /**
     * 以 JSON 数组格式导入一批数据。
     *
     * @param request 导入请求（label 决定幂等性：同一分片重试复用同一 label）
     */
    LoadResult load(LoadRequest request);

    /**
     * 导入请求。
     *
     * @param fenodes        FE 地址（host:port，HTTP 端口），按顺序尝试
     * @param database       目标库
     * @param table          目标表
     * @param label          幂等标签；同一分片的所有重试必须相同
     * @param jsonRows       JSON 数组字符串（每行是对象）
     * @param timeoutSeconds HTTP 超时
     * @param sequenceColumn 目标的 sequence 列名（可空）。<b>预建表上必须传</b>：
     *                       表上声明了 sequence 列后，Stream Load 不带该属性会被 Doris 直接拒绝——
     *                       {@code [ANALYSIS_ERROR] Table xxx has sequence column, need to specify
     *                       the sequence column}（2026-12-11 真机实测）。
     */
    record LoadRequest(
            List<String> fenodes,
            String database,
            String table,
            String username,
            String password,
            String label,
            String jsonRows,
            int timeoutSeconds,
            String sequenceColumn) {

        /** 兼容构造：不带 sequence 列（非 sequence 表的既有调用与测试）。 */
        public LoadRequest(List<String> fenodes, String database, String table, String username,
                           String password, String label, String jsonRows, int timeoutSeconds) {
            this(fenodes, database, table, username, password, label, jsonRows, timeoutSeconds, null);
        }
    }

    /** 构造 Stream Load URL（保留给测试断言与排障）。 */
    static URI endpoint(String fenode, String database, String table) {
        return URI.create("http://" + fenode + "/api/" + database + "/" + table + "/_stream_load");
    }
}
