package com.dataark.engine.spec;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Doris 目标端（Flink CDC doris sink）。
 *
 * @param fenodes        FE 地址列表，元素为 {@code host:port}（HTTP 端口，默认 8030）
 * @param database       目标库名；未显式给出 route 时用于推导 {@code sink-table}
 * @param replicationNum 建表副本数（单机 Doris 必须为 1）
 * @param sinkProperties 透传给 Stream Load 的属性（键为完整选项名，如
 *                       {@code sink.properties.partial_columns}）。
 *                       <p>只放"确实需要"的项：默认空，避免把平台默认行为变成隐式契约。
 *                       部分列同步必须开 {@code partial_columns=true}，否则 Doris 会用默认值
 *                       覆盖未同步的列（见 ADR-0045）。
 * @param sequenceColumn 可选的 sequence 列（目标表列名）。
 *                       <p>设置后建表属性会带 {@code function_column.sequence_col}，
 *                       Doris 按该列比较新旧版本，**迟到的旧值不会再覆盖新值**；
 *                       不设置则是「按到达顺序覆盖」（B05 实测：旧值确实会覆盖新值）。
 */
public record DorisSink(
        List<String> fenodes,
        String username,
        String password,
        String database,
        int replicationNum,
        boolean lightSchemaChange,
        String sequenceColumn,
        Map<String, String> sinkProperties) {

    public DorisSink {
        sinkProperties = sinkProperties == null ? Map.of() : new LinkedHashMap<>(sinkProperties);
    }

    /** 兼容旧调用（不带 sequence 列与 sink 属性）。 */
    public DorisSink(
            List<String> fenodes,
            String username,
            String password,
            String database,
            int replicationNum,
            boolean lightSchemaChange) {
        this(fenodes, username, password, database, replicationNum, lightSchemaChange, null, Map.of());
    }

    /** 兼容旧调用（带 sequence 列、不带 sink 属性）。 */
    public DorisSink(
            List<String> fenodes,
            String username,
            String password,
            String database,
            int replicationNum,
            boolean lightSchemaChange,
            String sequenceColumn) {
        this(fenodes, username, password, database, replicationNum, lightSchemaChange, sequenceColumn, Map.of());
    }

    @Override
    public String toString() {
        return "DorisSink[fenodes=" + fenodes + ", username=" + username + ", password=***"
                + ", database=" + database + ", replicationNum=" + replicationNum
                + ", lightSchemaChange=" + lightSchemaChange
                + ", sequenceColumn=" + sequenceColumn
                + ", sinkProperties=" + sinkProperties + "]";
    }
}
