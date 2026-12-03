package com.dataark.server.engine;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 引擎设置覆盖值的存取（表 {@code engine_setting}，见 V021 迁移）。
 *
 * <p>只做纯存取：解析与校验在 {@link EngineSettingsService} 里，
 * 这样"读到脏数据怎么办"的决策集中在一处。
 */
@Repository
public class EngineSettingRepository {

    private final JdbcTemplate jdbc;

    public EngineSettingRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 全部覆盖项（键 → 原文）；空表表示全部跟随配置文件。 */
    public Map<String, String> findAll() {
        Map<String, String> overrides = new LinkedHashMap<>();
        jdbc.query("SELECT setting_key, setting_value FROM engine_setting",
                rs -> {
                    overrides.put(rs.getString("setting_key"), rs.getString("setting_value"));
                });
        return overrides;
    }

    public void upsert(String key, String value, String actor, Instant now) {
        jdbc.update("""
                INSERT INTO engine_setting (setting_key, setting_value, updated_by, updated_at)
                VALUES (?, ?, ?, ?)
                ON CONFLICT(setting_key) DO UPDATE SET
                    setting_value = excluded.setting_value,
                    updated_by = excluded.updated_by,
                    updated_at = excluded.updated_at
                """, key, value, actor, now.toString());
    }

    public void delete(String key) {
        jdbc.update("DELETE FROM engine_setting WHERE setting_key = ?", key);
    }
}
