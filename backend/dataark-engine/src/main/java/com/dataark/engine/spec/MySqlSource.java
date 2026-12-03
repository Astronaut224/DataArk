package com.dataark.engine.spec;

import java.util.List;
import java.util.Map;

/**
 * MySQL 数据源（Flink CDC mysql source）。
 *
 * <p>{@code password} 只在生成 YAML / 提交时使用；{@link #toString()} 已脱敏，
 * 严禁把该对象直接打进日志或响应。
 *
 * <p>{@code jdbcProperties} 会渲染为 {@code jdbc.properties.<key>: <value>}。
 * 典型用途：MySQL 8.x 默认 {@code caching_sha2_password}，非 TLS 连接必须
 * {@code allowPublicKeyRetrieval=true}，否则 CDC 建连直接失败
 * （已在真实 CDC 3.7 提交中复现）。
 *
 * @param tables 需要同步的表，元素为 {@code db.table}
 */
public record MySqlSource(
        String hostname,
        int port,
        String database,
        String username,
        String password,
        List<String> tables,
        String serverId,
        String serverTimeZone,
        Map<String, String> jdbcProperties) {

    public MySqlSource {
        jdbcProperties = jdbcProperties == null ? Map.of() : Map.copyOf(jdbcProperties);
    }

    @Override
    public String toString() {
        return "MySqlSource[hostname=" + hostname + ", port=" + port + ", database=" + database
                + ", username=" + username + ", password=***, tables=" + tables
                + ", serverId=" + serverId + ", serverTimeZone=" + serverTimeZone
                + ", jdbcProperties=" + jdbcProperties.keySet() + "]";
    }
}
