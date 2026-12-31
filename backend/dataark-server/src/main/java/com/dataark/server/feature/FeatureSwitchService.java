package com.dataark.server.feature;

import com.dataark.server.common.audit.AuditLogRepository;
import com.dataark.server.feature.dto.FeatureSwitchView;
import com.dataark.server.task.etl.EtlProperties;
import com.dataark.server.task.flinksql.FlinkSqlProperties;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 运行时功能开关：**配置文件默认值 + 库覆盖** 的合并与服务（ADR-0066）。
 *
 * <p>与引擎准入策略（{@code EngineSettingsService}）同构，三条硬约定：
 * <ol>
 *   <li><b>只有与默认值不同的项才落库</b>。等于默认值的写入直接删掉覆盖行，
 *       这样运维以后改 yml / 环境变量依然生效；</li>
 *   <li><b>脏数据不能拖垮平台</b>。库里被手工改坏时按「无覆盖」处理并告警，
 *       而不是让功能闸门抛异常；</li>
 *   <li><b>每次修改都留审计</b>（{@code FEATURE_SWITCH_UPDATE}），
 *       谁能打开 Flink SQL 这种能力要可追溯。</li>
 * </ol>
 *
 * <p>读取不做进程内缓存：管理页面修改后下一次 API 调用立即生效，且单实例部署下
 * 一次 SQLite 点查的成本可以忽略（与引擎设置同一口径）。
 */
@Service
public class FeatureSwitchService {

    private static final Logger log = LoggerFactory.getLogger(FeatureSwitchService.class);

    /** 审计动作名。 */
    public static final String AUDIT_ACTION = "FEATURE_SWITCH_UPDATE";

    private final FeatureSwitchRepository repository;
    private final FlinkSqlProperties flinkSqlProperties;
    private final EtlProperties etlProperties;
    private final AuditLogRepository auditLogRepository;

    public FeatureSwitchService(FeatureSwitchRepository repository,
                                FlinkSqlProperties flinkSqlProperties,
                                EtlProperties etlProperties,
                                AuditLogRepository auditLogRepository) {
        this.repository = repository;
        this.flinkSqlProperties = flinkSqlProperties;
        this.etlProperties = etlProperties;
        this.auditLogRepository = auditLogRepository;
    }

    /** 当前是否启用（能力闸门读它；不抛异常）。 */
    public boolean enabled(FeatureKey feature) {
        Map<String, FeatureSwitchRepository.Row> rows = repository.findAll();
        return resolve(feature, rows.get(feature.key()));
    }

    /** 设置页需要的数据：生效值 + 默认值 + 是否覆盖 + 最近修改人/时间。 */
    public List<FeatureSwitchView> view() {
        Map<String, FeatureSwitchRepository.Row> rows = repository.findAll();
        return Arrays.stream(FeatureKey.values())
                .map(feature -> toView(feature, rows.get(feature.key())))
                .toList();
    }

    /**
     * 保存单个开关（只写与默认值不同的项）。
     *
     * @param actor 操作者（写入 updated_by 与审计）
     */
    @Transactional
    public FeatureSwitchView update(FeatureKey feature, boolean enabled, String actor) {
        boolean defaultEnabled = defaultEnabled(feature);
        if (enabled == defaultEnabled) {
            repository.delete(feature.key());
        } else {
            repository.upsert(feature.key(), enabled, actor, Instant.now().toString());
        }
        auditLogRepository.record(AUDIT_ACTION, "feature", feature.key(),
                "enabled=" + enabled + (enabled == defaultEnabled ? "（跟随默认）" : "（页面覆盖）"));
        log.info("功能开关已更新 by={} feature={} enabled={} default={}",
                actor, feature.key(), enabled, defaultEnabled);
        return toView(feature, repository.findAll().get(feature.key()));
    }

    /** 配置文件里的默认值（不做任何覆盖）。 */
    boolean defaultEnabled(FeatureKey feature) {
        return switch (feature) {
            case FLINK_SQL -> flinkSqlProperties.active();
            case ETL -> etlProperties.etlEnabled();
        };
    }

    private FeatureSwitchView toView(FeatureKey feature, FeatureSwitchRepository.Row row) {
        boolean defaultEnabled = defaultEnabled(feature);
        boolean enabled = row == null ? defaultEnabled : parseOr(row.enabled(), feature, defaultEnabled);
        boolean overridden = row != null && enabled != defaultEnabled;
        return new FeatureSwitchView(
                feature.key(),
                feature.displayName(),
                feature.description(),
                feature.effectHint(),
                enabled,
                defaultEnabled,
                overridden,
                overridden ? row.updatedBy() : null,
                overridden ? parseInstantOrNull(row.updatedAt(), feature) : null);
    }

    private boolean resolve(FeatureKey feature, FeatureSwitchRepository.Row row) {
        boolean defaultEnabled = defaultEnabled(feature);
        return row == null ? defaultEnabled : parseOr(row.enabled(), feature, defaultEnabled);
    }

    private boolean parseOr(String raw, FeatureKey feature, boolean fallback) {
        String value = raw == null ? "" : raw.trim().toLowerCase();
        if ("1".equals(value) || "true".equals(value)) {
            return true;
        }
        if ("0".equals(value) || "false".equals(value)) {
            return false;
        }
        log.warn("feature_switch.{} 的 enabled 值 {} 不是布尔值，按默认值 {} 处理",
                feature.key(), raw, fallback);
        return fallback;
    }

    private Instant parseInstantOrNull(String raw, FeatureKey feature) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(raw.trim());
        } catch (DateTimeParseException e) {
            log.warn("feature_switch.{} 的 updated_at 值 {} 不是 ISO 时间，按空处理", feature.key(), raw);
            return null;
        }
    }
}
