package com.dataark.server.migration;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 迁移记录持久化。 */
@Repository
public class MigrationRepository {

    private static final String SELECT_BASE = """
            SELECT id, file_name, file_size, kind, kettle_name, step_count, migratable,
                   unsupported, report_json, draft_json, created_at
              FROM sync_migration
            """;

    private final JdbcTemplate jdbcTemplate;

    public MigrationRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void insert(MigrationRecord record) {
        jdbcTemplate.update("""
                INSERT INTO sync_migration (id, file_name, file_size, kind, kettle_name, step_count,
                                            migratable, unsupported, report_json, draft_json, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                record.id(), record.fileName(), record.fileSize(), record.kind(), record.kettleName(),
                record.stepCount(), record.migratable() ? 1 : 0, record.unsupported(),
                record.reportJson(), record.draftJson(), record.createdAt().toString());
    }

    /**
     * 回写草稿与"可自动迁移"标志（V0.3.0）。
     *
     * <p>只动这两列：report_json 保留原始解析结果，事后才能对比"人工改了什么"。
     */
    public void updateDraft(String id, String draftJson, boolean migratable) {
        jdbcTemplate.update(
                "UPDATE sync_migration SET draft_json = ?, migratable = ? WHERE id = ?",
                draftJson,
                migratable ? 1 : 0,
                id);
    }

    public Optional<MigrationRecord> findById(String id) {
        return jdbcTemplate.query(SELECT_BASE + " WHERE id = ?", (rs, rowNum) -> map(rs), id)
                .stream().findFirst();
    }

    public List<MigrationRecord> findAll(int limit) {
        return jdbcTemplate.query(SELECT_BASE + " ORDER BY created_at DESC LIMIT ?",
                (rs, rowNum) -> map(rs), limit);
    }

    private static MigrationRecord map(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new MigrationRecord(
                rs.getString("id"),
                rs.getString("file_name"),
                rs.getLong("file_size"),
                rs.getString("kind"),
                rs.getString("kettle_name"),
                rs.getInt("step_count"),
                rs.getInt("migratable") == 1,
                rs.getInt("unsupported"),
                rs.getString("report_json"),
                rs.getString("draft_json"),
                Instant.parse(rs.getString("created_at")));
    }
}
