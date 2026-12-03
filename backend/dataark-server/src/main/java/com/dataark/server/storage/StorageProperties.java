package com.dataark.server.storage;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 本地元数据库配置。
 *
 * @param sqlitePath SQLite 数据库文件路径；相对路径基于进程工作目录
 */
@ConfigurationProperties(prefix = "dataark.storage")
public record StorageProperties(String sqlitePath) {

    public StorageProperties {
        if (sqlitePath == null || sqlitePath.isBlank()) {
            sqlitePath = "./data/dataark.db";
        }
    }
}
