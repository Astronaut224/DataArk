package com.dataark.server.auth.sso;

import com.dataark.server.security.EncryptedSecret;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 统一登录配置的单行仓库。
 *
 * <p>用固定主键 {@link SsoSetting#SINGLETON_ID} + `INSERT ... ON CONFLICT DO UPDATE` 表达"只有一行"，
 * 而不是"先查再插/改"两步：后者在并发保存时会长出第二行，而这个表多一行就意味着配置来源有歧义。
 */
@Repository
public class SsoSettingRepository {

    private final JdbcTemplate jdbcTemplate;

    public SsoSettingRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public Optional<SsoSetting> find() {
        List<SsoSetting> rows = jdbcTemplate.query("""
                SELECT id, enabled, verify_url, psk_ciphertext, psk_nonce, psk_key_id,
                       auto_provision, default_landing_path, updated_by, updated_at, ui_saved_at
                  FROM sso_setting
                 WHERE id = ?
                """, (rs, n) -> new SsoSetting(
                        rs.getString("id"),
                        rs.getInt("enabled") == 1,
                        rs.getString("verify_url"),
                        rs.getString("psk_ciphertext"),
                        rs.getString("psk_nonce"),
                        rs.getString("psk_key_id"),
                        rs.getInt("auto_provision") == 1,
                        rs.getString("default_landing_path"),
                        rs.getString("updated_by"),
                        Instant.parse(rs.getString("updated_at")),
                        Instant.parse(rs.getString("ui_saved_at"))), SsoSetting.SINGLETON_ID);
        return rows.stream().findFirst();
    }

    /**
     * 覆盖保存。
     *
     * @param secret 新的密钥密文；{@code null} 表示"清除密钥"，调用方应传当前值以保持
     */
    public void save(boolean enabled, String verifyUrl, EncryptedSecret secret, boolean autoProvision,
                     String defaultLandingPath, String updatedBy, Instant now) {
        jdbcTemplate.update("""
                INSERT INTO sso_setting (id, enabled, verify_url, psk_ciphertext, psk_nonce, psk_key_id,
                                         auto_provision, default_landing_path, updated_by, updated_at, ui_saved_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(id) DO UPDATE SET
                    enabled = excluded.enabled,
                    verify_url = excluded.verify_url,
                    psk_ciphertext = excluded.psk_ciphertext,
                    psk_nonce = excluded.psk_nonce,
                    psk_key_id = excluded.psk_key_id,
                    auto_provision = excluded.auto_provision,
                    default_landing_path = excluded.default_landing_path,
                    updated_by = excluded.updated_by,
                    updated_at = excluded.updated_at
                """,
                SsoSetting.SINGLETON_ID,
                enabled ? 1 : 0,
                verifyUrl,
                secret == null ? null : secret.ciphertext(),
                secret == null ? null : secret.nonce(),
                secret == null ? null : secret.keyId(),
                autoProvision ? 1 : 0,
                defaultLandingPath,
                updatedBy,
                now.toString(),
                now.toString());
    }
}
