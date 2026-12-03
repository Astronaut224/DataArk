package com.dataark.server.storage;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.sql.DataSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * SQLite 元数据库装配。
 *
 * <p>设计取舍：
 * <ul>
 *   <li>管理端并发极低，连接池固定为 1，避免 SQLite 多写连接触发 SQLITE_BUSY；</li>
 *   <li>WAL 与 busy_timeout 在 {@link SchemaMigrator} 启动时设置（WAL 对数据库文件持久生效）；</li>
 *   <li>外键在每个连接建立时开启，保证删除数据源级联删除密文。</li>
 * </ul>
 */
@Configuration
@EnableConfigurationProperties(StorageProperties.class)
public class SqliteDataSourceConfig {

    @Bean
    public DataSource dataSource(StorageProperties properties) throws IOException {
        Path databaseFile = Path.of(properties.sqlitePath()).toAbsolutePath().normalize();
        Path parent = databaseFile.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        HikariConfig config = new HikariConfig();
        config.setPoolName("dataark-sqlite");
        config.setJdbcUrl("jdbc:sqlite:" + databaseFile);
        config.setDriverClassName("org.sqlite.JDBC");
        config.setMaximumPoolSize(1);
        config.setMinimumIdle(1);
        config.setConnectionTimeout(10_000);
        config.setConnectionInitSql("PRAGMA foreign_keys = ON");
        // 连接泄露保护：管理端请求都很短，超过 30s 视为缺陷
        config.setLeakDetectionThreshold(30_000);
        return new HikariDataSource(config);
    }
}
