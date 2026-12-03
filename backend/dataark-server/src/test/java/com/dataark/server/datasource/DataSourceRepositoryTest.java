package com.dataark.server.datasource;

import static org.assertj.core.api.Assertions.assertThat;

import com.dataark.server.security.EncryptedSecret;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

/**
 * SQLite 仓储集成测试（真实文件库，走完整迁移）。
 */
@SpringBootTest
@ActiveProfiles("test")
class DataSourceRepositoryTest {

    @Autowired
    private DataSourceRepository repository;

    private static String uniqueName() {
        return "repo-" + UUID.randomUUID();
    }

    private DataSourceRecord newRecord(String id, String name) {
        Instant now = Instant.now();
        return new DataSourceRecord(
                id, name, DataSourceType.MYSQL, "127.0.0.1", 3306, null, "demo", "reader",
                DataSourceStatus.UNKNOWN, null, 1, "备注", now, now, null, "GMT+08:00");
    }

    @Test
    @DisplayName("插入后可读取，字段与类型完整还原")
    void insertAndFind() {
        String id = "ds_repo_" + UUID.randomUUID();
        String name = uniqueName();

        repository.insert(newRecord(id, name));
        DataSourceRecord loaded = repository.findById(id).orElseThrow();

        assertThat(loaded.name()).isEqualTo(name);
        assertThat(loaded.type()).isEqualTo(DataSourceType.MYSQL);
        assertThat(loaded.host()).isEqualTo("127.0.0.1");
        assertThat(loaded.port()).isEqualTo(3306);
        assertThat(loaded.httpPort()).isNull();
        assertThat(loaded.database()).isEqualTo("demo");
        assertThat(loaded.status()).isEqualTo(DataSourceStatus.UNKNOWN);
        assertThat(loaded.configVersion()).isEqualTo(1);
        assertThat(loaded.createdAt()).isNotNull();
        assertThat(loaded.timeZone()).as("时区必须能落库并读回（否则 UI 配置等于没生效）").isEqualTo("GMT+08:00");
    }

    @Test
    @DisplayName("名称唯一性检查支持排除自身")
    void existsByNameExcludesSelf() {
        String id = "ds_repo_" + UUID.randomUUID();
        String name = uniqueName();
        repository.insert(newRecord(id, name));

        assertThat(repository.existsByName(name, null)).isTrue();
        assertThat(repository.existsByName(name, id)).isFalse();
        assertThat(repository.existsByName(uniqueName(), null)).isFalse();
    }

    @Test
    @DisplayName("更新会写入新字段与自增版本")
    void updateChangesFields() {
        String id = "ds_repo_" + UUID.randomUUID();
        DataSourceRecord original = newRecord(id, uniqueName());
        repository.insert(original);

        DataSourceRecord updated = new DataSourceRecord(
                id, original.name(), DataSourceType.MYSQL, "db.internal", 3307, null, "analytics", "sync",
                DataSourceStatus.UP, Instant.parse("2026-11-24T00:00:00Z"), 2, "新备注",
                original.createdAt(), Instant.now(), null, "UTC");
        repository.update(updated);

        DataSourceRecord loaded = repository.findById(id).orElseThrow();
        assertThat(loaded.host()).isEqualTo("db.internal");
        assertThat(loaded.port()).isEqualTo(3307);
        assertThat(loaded.username()).isEqualTo("sync");
        assertThat(loaded.status()).isEqualTo(DataSourceStatus.UP);
        assertThat(loaded.lastCheckedAt()).isEqualTo(Instant.parse("2026-11-24T00:00:00Z"));
        assertThat(loaded.configVersion()).isEqualTo(2);
        assertThat(loaded.timeZone()).isEqualTo("UTC");
    }

    @Test
    @DisplayName("密文可写入并按 datasourceId 读回")
    void savesSecret() {
        String id = "ds_repo_" + UUID.randomUUID();
        repository.insert(newRecord(id, uniqueName()));

        EncryptedSecret secret = new EncryptedSecret("cipher", "nonce", "k1");
        repository.saveSecret(id, secret);

        assertThat(repository.findSecret(id)).contains(secret);
        assertThat(repository.hasSecret(id)).isTrue();
        assertThat(repository.findDatasourceIdsWithSecret()).contains(id);
    }

    @Test
    @DisplayName("删除数据源级联删除密文（外键生效）")
    void deleteCascadesSecret() {
        String id = "ds_repo_" + UUID.randomUUID();
        repository.insert(newRecord(id, uniqueName()));
        repository.saveSecret(id, new EncryptedSecret("cipher", "nonce", "k1"));

        assertThat(repository.deleteById(id)).isTrue();

        assertThat(repository.findById(id)).isEmpty();
        assertThat(repository.findSecret(id)).isEmpty();
        Set<String> idsWithSecret = repository.findDatasourceIdsWithSecret();
        assertThat(idsWithSecret).doesNotContain(id);
    }

    @Test
    @DisplayName("删除不存在的记录返回 false，不抛异常")
    void deleteMissingReturnsFalse() {
        assertThat(repository.deleteById("ds_missing_" + UUID.randomUUID())).isFalse();
    }
}
