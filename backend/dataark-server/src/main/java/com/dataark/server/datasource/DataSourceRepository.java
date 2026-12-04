package com.dataark.server.datasource;

import com.dataark.server.security.EncryptedSecret;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/**
 * 数据源与密文的持久化访问。
 *
 * <p>所有 SQL 均为参数化语句；表名固定，不接受外部输入拼接。
 */
@Repository
public class DataSourceRepository {

    private static final RowMapper<DataSourceRecord> MAPPER = DataSourceRepository::mapRow;

    /** 单条 IN 语句的 id 个数上限（SQLite 默认 999 个变量，留余量）。 */
    private static final int CHUNK = 500;

    private final JdbcTemplate jdbcTemplate;

    public DataSourceRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public List<DataSourceRecord> findAll() {
        return jdbcTemplate.query(
                """
                SELECT id, name, type, host, port, http_port, database_name, username, status,
                       last_checked_at, config_version, description, created_at, updated_at, last_test_detail,
                       time_zone, snapshot_locking_mode
                FROM sync_datasource
                ORDER BY created_at, name
                """,
                MAPPER);
    }

    /**
     * 按 id 集合批量取（B08：列表页一次取回，避免 2N 次查询）。
     *
     * <p>按 {@link #CHUNK} 分批：SQLite 对单条语句的变量个数有上限（默认 999），
     * 任务上百后一次性 IN 会报 "too many SQL variables"。
     */
    public List<DataSourceRecord> findByIds(Collection<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        List<String> unique = ids.stream().filter(Objects::nonNull).distinct().toList();
        List<DataSourceRecord> rows = new ArrayList<>(unique.size());
        for (int start = 0; start < unique.size(); start += CHUNK) {
            List<String> slice = unique.subList(start, Math.min(unique.size(), start + CHUNK));
            String placeholders = String.join(",", Collections.nCopies(slice.size(), "?"));
            rows.addAll(jdbcTemplate.query(
                    """
                    SELECT id, name, type, host, port, http_port, database_name, username, status,
                           last_checked_at, config_version, description, created_at, updated_at, last_test_detail,
                           time_zone, snapshot_locking_mode
                    FROM sync_datasource
                    WHERE id IN (""" + placeholders + ")",
                    MAPPER,
                    slice.toArray()));
        }
        return rows;
    }

    public Optional<DataSourceRecord> findById(String id) {
        List<DataSourceRecord> rows = jdbcTemplate.query(
                """
                SELECT id, name, type, host, port, http_port, database_name, username, status,
                       last_checked_at, config_version, description, created_at, updated_at, last_test_detail,
                       time_zone, snapshot_locking_mode
                FROM sync_datasource
                WHERE id = ?
                """,
                MAPPER,
                id);
        return rows.stream().findFirst();
    }

    public boolean existsByName(String name, String excludeId) {
        Integer count = excludeId == null
                ? jdbcTemplate.queryForObject(
                        "SELECT COUNT(1) FROM sync_datasource WHERE name = ?", Integer.class, name)
                : jdbcTemplate.queryForObject(
                        "SELECT COUNT(1) FROM sync_datasource WHERE name = ? AND id <> ?",
                        Integer.class,
                        name,
                        excludeId);
        return count != null && count > 0;
    }

    public void insert(DataSourceRecord record) {
        jdbcTemplate.update(
                """
                INSERT INTO sync_datasource
                    (id, name, type, host, port, http_port, database_name, username, status,
                     last_checked_at, config_version, description, created_at, updated_at, last_test_detail,
                     time_zone, snapshot_locking_mode)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                record.id(),
                record.name(),
                record.type().name(),
                record.host(),
                record.port(),
                record.httpPort(),
                record.database(),
                record.username(),
                record.status().name(),
                toText(record.lastCheckedAt()),
                record.configVersion(),
                record.description(),
                toText(record.createdAt()),
                toText(record.updatedAt()),
                record.lastTestDetail(),
                record.timeZone(),
                record.snapshotLockingMode());
    }

    public void update(DataSourceRecord record) {
        jdbcTemplate.update(
                """
                UPDATE sync_datasource
                   SET name = ?, type = ?, host = ?, port = ?, http_port = ?, database_name = ?,
                       username = ?, status = ?, last_checked_at = ?, config_version = ?,
                       description = ?, updated_at = ?, last_test_detail = ?, time_zone = ?,
                       snapshot_locking_mode = ?
                 WHERE id = ?
                """,
                record.name(),
                record.type().name(),
                record.host(),
                record.port(),
                record.httpPort(),
                record.database(),
                record.username(),
                record.status().name(),
                toText(record.lastCheckedAt()),
                record.configVersion(),
                record.description(),
                toText(record.updatedAt()),
                record.lastTestDetail(),
                record.timeZone(),
                record.snapshotLockingMode(),
                record.id());
    }

    public boolean deleteById(String id) {
        return jdbcTemplate.update("DELETE FROM sync_datasource WHERE id = ?", id) > 0;
    }

    /**
     * 回写测试结论。
     *
     * @param detail 探测步骤明细（JSON，可为 null）；列表页的「能力分项」就靠它，
     *               只存 UP/DOWN 无法回答"能查还是能 CDC"
     */
    public void updateStatus(String id, DataSourceStatus status, Instant checkedAt, String detail) {
        jdbcTemplate.update(
                """
                UPDATE sync_datasource
                   SET status = ?, last_checked_at = ?, updated_at = ?, last_test_detail = ?
                 WHERE id = ?
                """,
                status.name(),
                toText(checkedAt),
                toText(Instant.now()),
                detail,
                id);
    }

    public void saveSecret(String datasourceId, EncryptedSecret secret) {
        String now = toText(Instant.now());
        int updated = jdbcTemplate.update(
                """
                UPDATE sync_datasource_secret
                   SET ciphertext = ?, nonce = ?, key_id = ?, updated_at = ?
                 WHERE datasource_id = ?
                """,
                secret.ciphertext(),
                secret.nonce(),
                secret.keyId(),
                now,
                datasourceId);
        if (updated == 0) {
            jdbcTemplate.update(
                    """
                    INSERT INTO sync_datasource_secret
                        (datasource_id, ciphertext, nonce, key_id, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """,
                    datasourceId,
                    secret.ciphertext(),
                    secret.nonce(),
                    secret.keyId(),
                    now,
                    now);
        }
    }

    public Optional<EncryptedSecret> findSecret(String datasourceId) {
        List<EncryptedSecret> rows = jdbcTemplate.query(
                "SELECT ciphertext, nonce, key_id FROM sync_datasource_secret WHERE datasource_id = ?",
                (rs, rowNum) -> new EncryptedSecret(rs.getString("ciphertext"), rs.getString("nonce"), rs.getString("key_id")),
                datasourceId);
        return rows.stream().findFirst();
    }

    public boolean hasSecret(String datasourceId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM sync_datasource_secret WHERE datasource_id = ?", Integer.class, datasourceId);
        return count != null && count > 0;
    }

    /** 一次性取回“已保存密码”的数据源 ID 集合，避免列表接口 N+1 查询。 */
    public Set<String> findDatasourceIdsWithSecret() {
        return new HashSet<>(jdbcTemplate.queryForList(
                "SELECT datasource_id FROM sync_datasource_secret", String.class));
    }

    private static DataSourceRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        Integer httpPort = rs.getObject("http_port") == null ? null : rs.getInt("http_port");
        return new DataSourceRecord(
                rs.getString("id"),
                rs.getString("name"),
                DataSourceType.valueOf(rs.getString("type")),
                rs.getString("host"),
                rs.getInt("port"),
                httpPort,
                rs.getString("database_name"),
                rs.getString("username"),
                DataSourceStatus.valueOf(rs.getString("status")),
                parseInstant(rs.getString("last_checked_at")),
                rs.getInt("config_version"),
                rs.getString("description"),
                parseInstant(rs.getString("created_at")),
                parseInstant(rs.getString("updated_at")),
                rs.getString("last_test_detail"),
                rs.getString("time_zone"),
                rs.getString("snapshot_locking_mode"));
    }

    private static Instant parseInstant(String value) {
        return value == null ? null : Instant.parse(value);
    }

    private static String toText(Instant value) {
        return value == null ? null : value.toString();
    }
}
