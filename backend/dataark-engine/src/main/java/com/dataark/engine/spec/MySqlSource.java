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
 * @param snapshotLockingMode Debezium 快照加锁模式（{@code none} / {@code minimal} / {@code extended}）；
 *                      {@code null} 表示不输出该选项（用连接器默认值）。现场 DBA 拒绝 RELOAD 时用
 *                      {@code none}：快照阶段不取全局读锁，也就无需 RELOAD 权限。
 *                      代价是初始快照不再保证时间点一致（默认走增量快照时影响有限，见 ADR）。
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
        Map<String, String> jdbcProperties,
        String snapshotLockingMode) {

    public MySqlSource {
        jdbcProperties = jdbcProperties == null ? Map.of() : Map.copyOf(jdbcProperties);
        // 平台内部用大写 NONE 表示「快照不加锁」（DataSourceService#validatedSnapshotLockingMode 的返回值，
        // 前端开关与接口都按 NONE 比较），而 Debezium 的取值是小写 none。
        // 归一化必须在这里做一次：否则 TaskSpecValidator 的白名单（小写）会把数据源上的合法开关判成非法配置，
        // 任务提交直接失败——现场 2026-12-04 整条同步任务因此起不来。
        snapshotLockingMode = (snapshotLockingMode == null || snapshotLockingMode.isBlank())
                ? null
                : snapshotLockingMode.trim().toLowerCase(java.util.Locale.ROOT);
    }

    /** 兼容未涉及加锁策略的调用方/测试：默认不输出该选项。 */
    public MySqlSource(
            String hostname,
            int port,
            String database,
            String username,
            String password,
            List<String> tables,
            String serverId,
            String serverTimeZone,
            Map<String, String> jdbcProperties) {
        this(hostname, port, database, username, password, tables, serverId, serverTimeZone, jdbcProperties, null);
    }

    /** 是否启用「快照不加锁」（免 RELOAD）。 */
    public boolean snapshotLockingDisabled() {
        return snapshotLockingMode != null && "none".equalsIgnoreCase(snapshotLockingMode.trim());
    }

    @Override
    public String toString() {
        return "MySqlSource[hostname=" + hostname + ", port=" + port + ", database=" + database
                + ", username=" + username + ", password=***, tables=" + tables
                + ", serverId=" + serverId + ", serverTimeZone=" + serverTimeZone
                + ", snapshotLockingMode=" + snapshotLockingMode
                + ", jdbcProperties=" + jdbcProperties.keySet() + "]";
    }
}
