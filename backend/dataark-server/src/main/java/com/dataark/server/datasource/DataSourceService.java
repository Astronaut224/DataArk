package com.dataark.server.datasource;

import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.audit.AuditLogRepository;
import com.dataark.server.datasource.dto.CreateDataSourceRequest;
import com.dataark.server.datasource.dto.DataSourceView;
import com.dataark.server.datasource.dto.TestConnectionRequest;
import com.dataark.server.datasource.dto.TestStoredConnectionRequest;
import com.dataark.server.datasource.dto.UpdateDataSourceRequest;
import com.dataark.server.datasource.probe.ConnectionTarget;
import com.dataark.server.datasource.probe.ConnectionTestResult;
import com.dataark.server.datasource.probe.ConnectionTestService;
import com.dataark.server.security.EncryptedSecret;
import com.dataark.server.security.SecretCipher;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 数据源管理服务。
 *
 * <p>职责边界：
 * <ul>
 *   <li>创建/修改时校验主机与端口、加密密码、写审计；</li>
 *   <li>读取时只返回 {@link DataSourceView}，永不回传密码或密文；</li>
 *   <li>连接测试委托 {@link ConnectionTestService}，测试结果不落库明文。</li>
 * </ul>
 */
@Service
public class DataSourceService {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int DORIS_DEFAULT_HTTP_PORT = 8030;

    private final DataSourceRepository repository;
    private final SecretCipher secretCipher;
    private final ConnectionTargetGuard guard;
    private final ConnectionTestService connectionTestService;
    private final AuditLogRepository auditLogRepository;
    private final ObjectMapper objectMapper;
    private final java.util.concurrent.Executor probeExecutor;
    private final boolean autoProbeEnabled;
    private final DataSourceCapabilities capabilities;

    public DataSourceService(
            DataSourceRepository repository,
            SecretCipher secretCipher,
            ConnectionTargetGuard guard,
            ConnectionTestService connectionTestService,
            AuditLogRepository auditLogRepository,
            ObjectMapper objectMapper,
            @org.springframework.beans.factory.annotation.Qualifier("datasourceProbeExecutor")
            java.util.concurrent.Executor probeExecutor,
            @org.springframework.beans.factory.annotation.Value(
                    "${dataark.datasource.auto-probe-enabled:true}") boolean autoProbeEnabled) {
        this.repository = repository;
        this.secretCipher = secretCipher;
        this.guard = guard;
        this.connectionTestService = connectionTestService;
        this.auditLogRepository = auditLogRepository;
        this.objectMapper = objectMapper;
        this.probeExecutor = probeExecutor;
        this.autoProbeEnabled = autoProbeEnabled;
        this.capabilities = new DataSourceCapabilities(objectMapper);
    }

    public List<DataSourceView> list() {
        Set<String> idsWithSecret = repository.findDatasourceIdsWithSecret();
        return repository.findAll().stream()
                .map(record -> toView(record, idsWithSecret.contains(record.id())))
                .toList();
    }

    public DataSourceView get(String id) {
        DataSourceRecord record = require(id);
        return toView(record, repository.hasSecret(id));
    }

    @Transactional
    public DataSourceView create(CreateDataSourceRequest request) {
        String name = request.name().trim();
        ensureNameAvailable(name, null);

        int port = resolvePort(request.type(), request.port());
        Integer httpPort = resolveHttpPort(request.type(), request.httpPort());
        String database = normalizeOptional(request.database());
        String description = normalizeOptional(request.description());
        String timeZone = validatedTimeZone(request.timeZone());
        String snapshotLockingMode = validatedSnapshotLockingMode(request.type(), request.snapshotLockingMode());
        guard.validate(request.type(), request.host(), port, httpPort, database);

        String id = newId();
        Instant now = Instant.now();
        // 未配置主密钥时这里直接抛错，绝不降级为明文存储
        EncryptedSecret secret = secretCipher.encrypt(id, request.password());

        DataSourceRecord record = new DataSourceRecord(
                id,
                name,
                request.type(),
                request.host().trim(),
                port,
                httpPort,
                database,
                request.username().trim(),
                DataSourceStatus.UNKNOWN,
                null,
                1,
                description,
                now,
                now,
                null,
                timeZone,
                snapshotLockingMode);
        repository.insert(record);
        repository.saveSecret(id, secret);
        scheduleAutoProbe(id);
        auditLogRepository.record("DATASOURCE_CREATE", "datasource", id, "type=" + record.type() + ",name=" + name);
        return toView(record, true);
    }

    @Transactional
    public DataSourceView update(String id, UpdateDataSourceRequest request) {
        DataSourceRecord existing = require(id);
        String name = request.name().trim();
        ensureNameAvailable(name, id);

        int port = resolvePort(request.type(), request.port());
        Integer httpPort = resolveHttpPort(request.type(), request.httpPort());
        String database = normalizeOptional(request.database());
        String timeZone = validatedTimeZone(request.timeZone());
        String snapshotLockingMode = validatedSnapshotLockingMode(request.type(), request.snapshotLockingMode());
        guard.validate(request.type(), request.host(), port, httpPort, database);

        String host = request.host().trim();
        String username = request.username().trim();
        boolean connectionChanged = connectionChanged(existing, request.type(), host, port, httpPort, database, username);

        boolean passwordRotated = isProvided(request.password());
        if (passwordRotated) {
            // 提前加密：密钥缺失时整个更新回滚，不会出现“配置已改但密码未更新”的半成品
            repository.saveSecret(id, secretCipher.encrypt(id, request.password()));
        }

        DataSourceRecord updated = new DataSourceRecord(
                id,
                name,
                request.type(),
                host,
                port,
                httpPort,
                database,
                username,
                connectionChanged ? DataSourceStatus.UNKNOWN : existing.status(),
                connectionChanged ? null : existing.lastCheckedAt(),
                existing.configVersion() + 1,
                normalizeOptional(request.description()),
                existing.createdAt(),
                Instant.now(),
                connectionChanged ? null : existing.lastTestDetail(),
                timeZone,
                snapshotLockingMode);
        repository.update(updated);
        auditLogRepository.record(
                "DATASOURCE_UPDATE",
                "datasource",
                id,
                "type=" + updated.type() + ",name=" + name + ",passwordRotated=" + passwordRotated
                        + ",connectionChanged=" + connectionChanged);
        return toView(updated, repository.hasSecret(id));
    }

    @Transactional
    public void delete(String id) {
        DataSourceRecord existing = require(id);
        repository.deleteById(id);
        auditLogRepository.record("DATASOURCE_DELETE", "datasource", id, "name=" + existing.name());
    }

    /** 使用临时连接信息测试，不落库。 */
    public ConnectionTestResult testInline(TestConnectionRequest request) {
        int port = resolvePort(request.type(), request.port());
        Integer httpPort = resolveHttpPort(request.type(), request.httpPort());
        String database = normalizeOptional(request.database());
        guard.validate(request.type(), request.host(), port, httpPort, database);
        return connectionTestService.test(new ConnectionTarget(
                request.type(),
                request.host().trim(),
                port,
                httpPort,
                database,
                request.username().trim(),
                request.password(),
                "NONE".equals(validatedSnapshotLockingMode(request.type(), request.snapshotLockingMode()))));
    }

    /** 使用已保存配置测试；密码可临时覆盖（覆盖值不写库）。 */
    @Transactional
    public ConnectionTestResult testStored(String id, TestStoredConnectionRequest request) {
        DataSourceRecord record = require(id);
        String password = isProvided(request == null ? null : request.password())
                ? request.password()
                : decryptStoredPassword(id);
        guard.validate(record.type(), record.host(), record.port(), record.httpPort(), record.database());

        ConnectionTestResult result = connectionTestService.test(new ConnectionTarget(
                record.type(),
                record.host(),
                record.port(),
                record.httpPort(),
                record.database(),
                record.username(),
                password,
                record.snapshotLockingNone()));
        repository.updateStatus(
                id,
                result.success() ? DataSourceStatus.UP : DataSourceStatus.DOWN,
                result.checkedAt(),
                serializeDetail(result));
        auditLogRepository.record("DATASOURCE_TEST", "datasource", id, "success=" + result.success());
        return result;
    }

    /**
     * 把探测结果序列化后落库。
     *
     * <p>失败时返回 {@code null} 而不是抛异常：探测本身已经成功返回给调用方了，
     * 不能因为"存明细"失败就把整次测试判成失败。界面会退化成"未检测"，比谎报可用安全。
     */
    private String serializeDetail(ConnectionTestResult result) {
        try {
            return objectMapper.writeValueAsString(result);
        } catch (Exception ex) {
            return null;
        }
    }

    /**
     * 保存后自动探测（V0.3.0）。
     *
     * <p>三个刻意的约束：
     * <ol>
     *   <li><b>事务提交后才探测</b>：在 {@code @Transactional} 方法里直接跑异步任务，
     *       子线程可能读到未提交的旧记录（甚至查不到刚插入的行），探测结果会写回错误对象；</li>
     *   <li><b>失败只记日志</b>：探测是"顺手补一次状态"，不能因为它让保存失败或回滚；</li>
     *   <li><b>没有凭据就不探测</b>：缺密码时探测必然失败，只会把状态污染成 DOWN。</li>
     * </ol>
     */
    private void scheduleAutoProbe(String id) {
        if (!autoProbeEnabled) {
            // 测试与离线环境关掉：探测会真的连外部库，用例不该依赖网络
            return;
        }
        if (!repository.hasSecret(id)) {
            return;
        }
        Runnable task = () -> probeExecutor.execute(() -> {
            try {
                probeAndPersist(id);
            } catch (RuntimeException ex) {
                // 探测失败不影响保存：状态保持原样，用户仍可在列表里手动点测试
                org.slf4j.LoggerFactory.getLogger(DataSourceService.class)
                        .debug("保存后自动探测失败 datasource={}: {}", id, ex.getMessage());
            }
        });

        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            task.run();
                        }
                    });
        } else {
            task.run();
        }
    }

    /** 用已保存凭据探测一次并回写状态与能力明细（不抛错给调用方）。 */
    private void probeAndPersist(String id) {
        DataSourceRecord record = require(id);
        String password = decryptStoredPassword(id);
        guard.validate(record.type(), record.host(), record.port(), record.httpPort(), record.database());
        ConnectionTestResult result = connectionTestService.test(new ConnectionTarget(
                record.type(),
                record.host(),
                record.port(),
                record.httpPort(),
                record.database(),
                record.username(),
                password,
                record.snapshotLockingNone()));
        repository.updateStatus(
                id,
                result.success() ? DataSourceStatus.UP : DataSourceStatus.DOWN,
                result.checkedAt(),
                serializeDetail(result));
    }

    private String decryptStoredPassword(String id) {
        EncryptedSecret secret = repository.findSecret(id)
                .orElseThrow(() -> ApiException.badRequest("该数据源尚未保存密码，请填写密码后重试"));
        return secretCipher.decrypt(id, secret);
    }

    private DataSourceRecord require(String id) {
        return repository.findById(id)
                .orElseThrow(() -> ApiException.notFound("数据源不存在: " + id));
    }

    private void ensureNameAvailable(String name, String excludeId) {
        if (repository.existsByName(name, excludeId)) {
            throw ApiException.conflict("数据源名称已存在: " + name);
        }
    }

    private static boolean connectionChanged(
            DataSourceRecord existing,
            DataSourceType type,
            String host,
            int port,
            Integer httpPort,
            String database,
            String username) {
        return existing.type() != type
                || !existing.host().equals(host)
                || existing.port() != port
                || !Objects.equals(existing.httpPort(), httpPort)
                || !Objects.equals(existing.database(), database)
                || !existing.username().equals(username);
    }

    private static int resolvePort(DataSourceType type, Integer port) {
        return port == null ? type.jdbcPort() : port;
    }

    private static Integer resolveHttpPort(DataSourceType type, Integer httpPort) {
        if (type == DataSourceType.MYSQL) {
            if (httpPort != null) {
                throw ApiException.badRequest("MySQL 数据源不应配置 HTTP 端口");
            }
            return null;
        }
        return httpPort == null ? DORIS_DEFAULT_HTTP_PORT : httpPort;
    }

    private static boolean isProvided(String value) {
        return value != null && !value.isBlank();
    }

    private static String normalizeOptional(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String newId() {
        return "ds_" + Long.toString(Math.abs(RANDOM.nextLong()), 36);
    }

    private DataSourceView toView(DataSourceRecord record, boolean secretConfigured) {
        return new DataSourceView(
                record.id(),
                record.name(),
                record.type(),
                record.host(),
                record.port(),
                record.httpPort(),
                record.database(),
                record.username(),
                record.status(),
                record.lastCheckedAt(),
                record.configVersion(),
                record.description(),
                record.createdAt(),
                record.updatedAt(),
                secretConfigured,
                capabilities.derive(record.type(), record.lastTestDetail(), record.lastCheckedAt()),
                record.timeZone(),
                record.snapshotLockingMode());
    }

    /**
     * 校验并规范化时区；空表示「提交时自动探测」。
     *
     * <p>为什么要在保存时就校验：`CST` 这类缩写有歧义，放过去只会在提交后
     * 由 Debezium 抛异常、作业崩溃重启——把错误提前到填表阶段。
     */
    private static String validatedTimeZone(String raw) {
        try {
            return SourceTimeZones.normalizeConfigured(raw);
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest(e.getMessage());
        }
    }

    /**
     * 校验「快照加锁策略」：空 = 默认（加锁）；{@code NONE} = 不加锁（免 RELOAD）。
     *
     * <p>为什么只暴露 {@code NONE} 而不把 minimal/extended 也放出来：那两种都要
     * {@code FLUSH TABLES WITH READ LOCK}，也就是都要 RELOAD——正是现场要绕开的东西，
     * 放开只会让人误以为"选一个就能解决权限问题"。
     */
    private static String validatedSnapshotLockingMode(DataSourceType type, String raw) {
        String normalized = normalizeOptional(raw);
        if (normalized == null) {
            return null;
        }
        if (type != DataSourceType.MYSQL) {
            throw ApiException.badRequest("「快照不加锁」只对 MySQL 源库有意义（Doris 为目标库）");
        }
        if (!"NONE".equalsIgnoreCase(normalized)) {
            throw ApiException.badRequest("snapshotLockingMode 只支持 NONE（快照不加锁），留空表示默认加锁");
        }
        return "NONE";
    }
}
