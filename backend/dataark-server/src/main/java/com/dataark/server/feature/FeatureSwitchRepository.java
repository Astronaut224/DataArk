package com.dataark.server.feature;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 功能开关覆盖值的存取（表 {@code feature_switch}，见 V040 迁移）。
 *
 * <p>只做纯存取：默认值合并、脏数据降级与审计都在 {@link FeatureSwitchService} 里。
 */
@Repository
public class FeatureSwitchRepository {

    /** 一条覆盖行。enabled 保留原文，由服务层解析并处理脏数据。 */
    public record Row(String enabled, String updatedBy, String updatedAt) {
    }

    private final JdbcTemplate jdbc;

    public FeatureSwitchRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 全部覆盖项（feature_key → 行）；空表表示全部跟随配置文件。 */
    public Map<String, Row> findAll() {
        Map<String, Row> rows = new LinkedHashMap<>();
        jdbc.query("SELECT feature_key, enabled, updated_by, updated_at FROM feature_switch",
                rs -> {
                    rows.put(rs.getString("feature_key"), new Row(
                            rs.getString("enabled"),
                            rs.getString("updated_by"),
                            rs.getString("updated_at")));
                });
        return rows;
    }

    public void upsert(String key, boolean enabled, String actor, String now) {
        jdbc.update("""
                INSERT INTO feature_switch (feature_key, enabled, updated_by, updated_at)
                VALUES (?, ?, ?, ?)
                ON CONFLICT(feature_key) DO UPDATE SET
                    enabled = excluded.enabled,
                    updated_by = excluded.updated_by,
                    updated_at = excluded.updated_at
                """, key, enabled ? 1 : 0, actor, now);
    }

    public void delete(String key) {
        jdbc.update("DELETE FROM feature_switch WHERE feature_key = ?", key);
    }
}
