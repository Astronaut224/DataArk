package com.dataark.server.datasource.dto;

import com.dataark.server.datasource.DataSourceCapabilities;
import com.dataark.server.datasource.DataSourceStatus;
import com.dataark.server.datasource.DataSourceType;
import java.time.Instant;

/**
 * 数据源对外视图：**不包含密码或密文**，只给出是否已保存凭据。
 *
 * @param secretConfigured 是否已保存密码（true 表示可用已保存凭据发起测试）
 * @param capabilities     能力分项（JDBC / CDC / Stream Load）；CDC 目前恒为未检测
 */
public record DataSourceView(
        String id,
        String name,
        DataSourceType type,
        String host,
        int port,
        Integer httpPort,
        String database,
        String username,
        DataSourceStatus status,
        Instant lastCheckedAt,
        int configVersion,
        String description,
        Instant createdAt,
        Instant updatedAt,
        boolean secretConfigured,
        DataSourceCapabilities.Capabilities capabilities,
        String timeZone,
        String snapshotLockingMode) {
}
