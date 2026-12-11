package com.dataark.server.metadata;

import com.dataark.server.common.api.ApiException;
import com.dataark.server.datasource.ConnectionTargetGuard;
import com.dataark.server.datasource.DataSourceRecord;
import com.dataark.server.datasource.DataSourceRepository;
import com.dataark.server.datasource.probe.ConnectionTarget;
import com.dataark.server.security.EncryptedSecret;
import com.dataark.server.security.SecretCipher;
import java.util.List;
import org.springframework.stereotype.Service;

/**
 * 元数据只读服务。
 *
 * <p>职责边界：
 * <ul>
 *   <li>库名只取数据源配置，**不接受请求方指定**，避免跨库探测；</li>
 *   <li>表名经 {@link SqlIdentifiers} 白名单校验后再进入读取器；</li>
 *   <li>密码在内存中解密后仅用于建立只读连接，不写日志、不回传。</li>
 * </ul>
 */
@Service
public class MetadataService {

    private final DataSourceRepository repository;
    private final SecretCipher secretCipher;
    private final ConnectionTargetGuard guard;
    private final MetadataReader reader;

    public MetadataService(
            DataSourceRepository repository,
            SecretCipher secretCipher,
            ConnectionTargetGuard guard,
            MetadataReader reader) {
        this.repository = repository;
        this.secretCipher = secretCipher;
        this.guard = guard;
        this.reader = reader;
    }

    public List<TableInfo> listTables(String datasourceId) {
        return reader.listTables(resolveTarget(datasourceId));
    }

    public TableSchema readTable(String datasourceId, String table) {
        String safeTable = requireTable(table);
        return reader.readTable(resolveTarget(datasourceId), safeTable);
    }

    /**
     * 单列取值区间（补数/核对一键填充）。
     *
     * <p>表名与列名都过白名单；只执行固定聚合 SQL。
     */
    /** 目标表行数（用于 Filter 变更的风险判断）。 */
    public long countRows(String datasourceId, String table) {
        String safeTable = requireTable(table);
        return reader.countRows(resolveTarget(datasourceId), safeTable);
    }

    public TableBounds bounds(String datasourceId, String table, String column) {
        String safeTable = requireTable(table);
        String safeColumn = requireColumn(column);
        return reader.bounds(resolveTarget(datasourceId), safeTable, safeColumn);
    }

    /**
     * 用调用方已解密好的连接信息读表结构（B22 核对用）。
     *
     * <p>为什么不复用 {@link #readTable(String, String)}：核对侧已经持有
     * {@code DataSourceRecord} 与解密后的密码（分片扫描要用），再按 datasourceId
     * 查一遍库纯属多余；但**表名校验与连接目标守卫必须保留**，
     * 所以这里同样过 {@code guard} 与 {@link SqlIdentifiers}。
     *
     * @param record   数据源记录（库名取配置值，不接受请求方指定）
     * @param password 已解密的密码（只在本次调用栈内使用）
     * @param table    表名（在此校验，非法直接 400）
     */
    public TableSchema readTableFor(DataSourceRecord record, String password, String table) {
        String safeTable = requireTable(table);
        guard.validate(record.type(), record.host(), record.port(), record.httpPort(), record.database());
        ConnectionTarget target = new ConnectionTarget(
                record.type(),
                record.host(),
                record.port(),
                record.httpPort(),
                record.database(),
                record.username(),
                password);
        return reader.readTable(target, safeTable);
    }

    private String requireTable(String table) {
        try {
            return SqlIdentifiers.requireIdentifier(table, "表名");
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest(e.getMessage());
        }
    }

    private String requireColumn(String column) {
        try {
            return SqlIdentifiers.requireIdentifier(column, "列名");
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest(e.getMessage());
        }
    }

    private ConnectionTarget resolveTarget(String datasourceId) {
        DataSourceRecord record = repository.findById(datasourceId)
                .orElseThrow(() -> ApiException.notFound("数据源不存在: " + datasourceId));
        if (record.database() == null || record.database().isBlank()) {
            throw ApiException.badRequest("该数据源未配置库名，无法读取元数据；请先编辑数据源补充库名");
        }
        guard.validate(record.type(), record.host(), record.port(), record.httpPort(), record.database());

        EncryptedSecret secret = repository.findSecret(datasourceId)
                .orElseThrow(() -> ApiException.badRequest("该数据源尚未保存密码，无法读取元数据"));
        String password = secretCipher.decrypt(datasourceId, secret);

        return new ConnectionTarget(
                record.type(),
                record.host(),
                record.port(),
                record.httpPort(),
                record.database(),
                record.username(),
                password);
    }
}
