package com.dataark.server.datasource;

import java.time.Instant;

/**
 * 数据源非敏感信息（密码不在本记录中，单独存放于密文表）。
 *
 * @param id            数据源 ID（前缀 ds_ + 随机串）
 * @param name          业务名称，全局唯一
 * @param type          MYSQL / DORIS
 * @param host          主机名或 IP（不含协议、端口、路径）
 * @param port          JDBC 端口
 * @param httpPort      Doris FE HTTP 端口；MySQL 为 {@code null}
 * @param database      默认库名，可为空
 * @param username      连接账号
 * @param status        最近一次测试结果
 * @param lastCheckedAt 最近一次测试时间
 * @param configVersion 配置版本，每次修改自增（为后续任务版本快照预留）
 * @param description   备注
 * @param createdAt     创建时间
 * @param updatedAt     更新时间
 * @param lastTestDetail 最近一次连接测试的步骤明细（JSON，可为 null）
 * @param timeZone      源库服务器时区（如 {@code GMT+08:00}、{@code Asia/Shanghai}）；
 *                      {@code null}/空表示提交时自动探测。见 {@link SourceTimeZones}
 * @param snapshotLockingMode 快照加锁策略：{@code null}=默认（加锁，需 RELOAD），
 *                      {@code NONE}=快照不加锁（免 RELOAD）。仅 MySQL 源库有意义
 */
public record DataSourceRecord(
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
        String lastTestDetail,
        String timeZone,
        String snapshotLockingMode) {

    /** 兼容不关心加锁策略的调用方（测试数据构造等），默认按「快照加锁」处理。 */
    public DataSourceRecord(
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
            String lastTestDetail,
            String timeZone) {
        this(id, name, type, host, port, httpPort, database, username, status, lastCheckedAt,
                configVersion, description, createdAt, updatedAt, lastTestDetail, timeZone, null);
    }

    /** 是否启用「快照不加锁」。 */
    public boolean snapshotLockingNone() {
        return snapshotLockingMode != null && "NONE".equalsIgnoreCase(snapshotLockingMode.trim());
    }
}
