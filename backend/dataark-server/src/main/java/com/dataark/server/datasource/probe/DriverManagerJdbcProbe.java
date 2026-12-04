package com.dataark.server.datasource.probe;

import com.dataark.server.datasource.DataSourceType;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.springframework.stereotype.Component;

/**
 * 默认 JDBC 探测实现：建连 → {@code SELECT 1} → 读取产品版本。
 *
 * <p>MySQL 额外采集「CDC 预检」所需的事实（全部只读，不写库、不改配置）：
 * <ul>
 *   <li>{@code SELECT CURRENT_USER()}：生成 GRANT 语句要用的账号；</li>
 *   <li>{@code SHOW GRANTS}：授权文本（不展开角色授权，故需配合实测）；</li>
 *   <li>{@code SHOW VARIABLES}：binlog 相关系统变量；</li>
 *   <li>{@code SHOW MASTER STATUS} / {@code SHOW BINLOG EVENTS LIMIT 1}：实测复制权限。
 *       <b>刻意不测 {@code FLUSH TABLES WITH READ LOCK}</b>——那会真的锁住生产源库。</li>
 * </ul>
 *
 * <p>采集失败绝不影响连接测试本身：拿不到就是拿不到，由预检如实报「无法判定」，
 * 不能因为"顺手多查了几句"把一次成功的连接判成失败。
 *
 * <p>账号密码通过 {@link Properties} 传递，绝不拼进 URL；连接使用后立即关闭，不复用连接池，
 * 避免把测试连接留在池里影响正式任务。
 */
@Component
public class DriverManagerJdbcProbe implements JdbcProbe {

    /** binlog 预检需要的变量；不存在的变量不会出现在结果里（8.4 已移除 binlog_format）。 */
    private static final String BINLOG_VARIABLES_SQL = "SHOW VARIABLES WHERE Variable_name IN ("
            + "'log_bin','binlog_format','binlog_row_image','binlog_row_value_options',"
            + "'binlog_expire_logs_seconds','expire_logs_days','binlog_do_db','binlog_ignore_db')";

    private final ProbeProperties properties;

    public DriverManagerJdbcProbe(ProbeProperties properties) {
        this.properties = properties;
    }

    @Override
    public JdbcProbeResult check(ConnectionTarget target, int connectTimeoutMs, int readTimeoutMs)
            throws SQLException {
        String url = JdbcUrls.build(target.host(), target.port(), target.database(), properties);

        Properties connectionProperties = new Properties();
        connectionProperties.setProperty("user", target.username());
        connectionProperties.setProperty("password", target.password());

        try (Connection connection = DriverManager.getConnection(url, connectionProperties)) {
            try (Statement statement = connection.createStatement();
                    ResultSet resultSet = statement.executeQuery("SELECT 1")) {
                if (!resultSet.next()) {
                    throw new SQLException("SELECT 1 未返回结果", "08001");
                }
            }
            ServerFacts facts = target.type() == DataSourceType.MYSQL
                    ? collectMysqlFacts(connection)
                    : ServerFacts.empty();
            return new JdbcProbeResult(
                    connection.getMetaData().getDatabaseProductName(),
                    connection.getMetaData().getDatabaseProductVersion(),
                    facts);
        }
    }

    // ------------------------------------------------------------------ 采集

    private static ServerFacts collectMysqlFacts(Connection connection) {
        String currentUser = queryScalar(connection, "SELECT CURRENT_USER()");
        List<String> grants = queryStrings(connection, "SHOW GRANTS");
        Map<String, String> variables = queryVariables(connection);

        Map<String, CapabilityProbe> capabilities = new LinkedHashMap<>();
        Map<String, String> notes = new LinkedHashMap<>();
        ProbeOutcome masterStatus = probeStatement(connection, "SHOW BINARY LOG STATUS", "SHOW MASTER STATUS");
        capabilities.put(ServerFacts.MASTER_STATUS, masterStatus.state());
        if (masterStatus.note() != null) {
            notes.put(ServerFacts.MASTER_STATUS, masterStatus.note());
        }
        ProbeOutcome binlogEvents = probeStatement(connection, "SHOW BINLOG EVENTS LIMIT 1");
        capabilities.put(ServerFacts.BINLOG_EVENTS, binlogEvents.state());
        if (binlogEvents.note() != null) {
            notes.put(ServerFacts.BINLOG_EVENTS, binlogEvents.note());
        }
        return new ServerFacts(currentUser, grants, variables, capabilities, notes);
    }

    private static String queryScalar(Connection connection, String sql) {
        try (Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery(sql)) {
            return result.next() ? result.getString(1) : null;
        } catch (SQLException e) {
            return null;
        }
    }

    private static List<String> queryStrings(Connection connection, String sql) {
        List<String> values = new ArrayList<>();
        try (Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery(sql)) {
            while (result.next()) {
                String value = result.getString(1);
                if (value != null) {
                    values.add(value);
                }
            }
        } catch (SQLException e) {
            return List.of();
        }
        return values;
    }

    private static Map<String, String> queryVariables(Connection connection) {
        Map<String, String> variables = new LinkedHashMap<>();
        try (Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery(BINLOG_VARIABLES_SQL)) {
            while (result.next()) {
                variables.put(result.getString(1).toLowerCase(java.util.Locale.ROOT), result.getString(2));
            }
        } catch (SQLException e) {
            return Map.of();
        }
        return variables;
    }

    /** 一条能力实测的结果。 */
    private record ProbeOutcome(CapabilityProbe state, String note) {
    }

    /**
     * 执行一条只读语句判断权限。
     *
     * @param fallbacks 依次尝试的备选语句：8.4 用 {@code SHOW BINARY LOG STATUS}，
     *                  8.0 只认 {@code SHOW MASTER STATUS}，先试新的再回落
     */
    private static ProbeOutcome probeStatement(Connection connection, String... fallbacks) {
        String lastNote = null;
        for (String sql : fallbacks) {
            try (Statement statement = connection.createStatement()) {
                statement.setQueryTimeout(5);
                try (ResultSet ignored = statement.executeQuery(sql)) {
                    return new ProbeOutcome(CapabilityProbe.OK, null);
                }
            } catch (SQLException e) {
                if (e.getErrorCode() == 1227) {
                    return new ProbeOutcome(CapabilityProbe.DENIED, "需要相应复制权限");
                }
                if (e.getErrorCode() == 1064) {
                    // 语法不支持：换下一条备选语句
                    lastNote = "服务端不支持该语句语法";
                    continue;
                }
                if (e.getErrorCode() == 1381) {
                    // 未开启二进制日志：权限没问题，但位点无从读取
                    return new ProbeOutcome(CapabilityProbe.OK, "未开启二进制日志，无从读取位点");
                }
                return new ProbeOutcome(CapabilityProbe.UNKNOWN, "执行失败（vendor code " + e.getErrorCode() + "）");
            }
        }
        return new ProbeOutcome(CapabilityProbe.UNKNOWN, lastNote);
    }
}
