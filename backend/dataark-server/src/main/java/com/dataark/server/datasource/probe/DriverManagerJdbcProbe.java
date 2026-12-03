package com.dataark.server.datasource.probe;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import org.springframework.stereotype.Component;

/**
 * 默认 JDBC 探测实现：建连 → {@code SELECT 1} → 读取产品版本。
 *
 * <p>账号密码通过 {@link Properties} 传递，绝不拼进 URL；连接使用后立即关闭，不复用连接池，
 * 避免把测试连接留在池里影响正式任务。
 */
@Component
public class DriverManagerJdbcProbe implements JdbcProbe {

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
            return new JdbcProbeResult(
                    connection.getMetaData().getDatabaseProductName(),
                    connection.getMetaData().getDatabaseProductVersion());
        }
    }
}
