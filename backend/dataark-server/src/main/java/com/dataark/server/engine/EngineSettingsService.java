package com.dataark.server.engine;

import com.dataark.server.common.audit.AuditLogRepository;
import com.dataark.server.config.EngineProperties;
import com.dataark.server.engine.dto.EngineSettingsDefaults;
import com.dataark.server.engine.dto.EngineSettingsView;
import com.dataark.server.engine.dto.UpdateEngineSettingsRequest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 引擎准入策略：**配置文件默认值 + 界面覆盖** 的合并与服务。
 *
 * <p>为什么需要它（而不是直接读 {@link EngineProperties}）：
 * slot 上限、内存余量下限这些参数会随集群容量调整，以前每改一次都要改 yml 并重启进程——
 * 而重启会让所有人重新登录（会话在进程内，见 B37）。放进库里，改完下一次提交/排队推进即生效。
 *
 * <p>三条硬约定：
 * <ol>
 *   <li><b>只有与默认值不同的项才落库</b>。等于默认值的项直接删掉覆盖行，
 *       这样运维以后改 yml 依然生效，不会被一条历史覆盖悄悄挡住；</li>
 *   <li><b>脏数据不能拖垮平台</b>。库里被手工改坏（比如 {@code slot-budget=abc}）时
 *       按"无覆盖"处理并告警，而不是让提交全部失败——配置可修，平台不能挂；</li>
 *   <li><b>只影响平台准入，不改集群</b>。slots 数量是 Flink 部署期的事，
 *       这里改的只是"平台自己最多用多少 / 什么时候排队"。</li>
 * </ol>
 */
@Service
public class EngineSettingsService {

    private static final Logger log = LoggerFactory.getLogger(EngineSettingsService.class);

    static final String KEY_SLOT_BUDGET = "slot-budget";
    static final String KEY_MIN_FREE_MEMORY_MB = "min-free-memory-mb";
    static final String KEY_QUEUE_ENABLED = "queue-enabled";
    static final String KEY_QUEUE_INTERVAL_SECONDS = "queue-interval-seconds";
    static final String KEY_QUEUE_TIMEOUT_SECONDS = "queue-timeout-seconds";
    static final String KEY_MAX_PARALLELISM_PER_TASK = "max-parallelism-per-task";

    private static final Set<String> KNOWN_KEYS = Set.of(
            KEY_SLOT_BUDGET, KEY_MIN_FREE_MEMORY_MB, KEY_QUEUE_ENABLED,
            KEY_QUEUE_INTERVAL_SECONDS, KEY_QUEUE_TIMEOUT_SECONDS, KEY_MAX_PARALLELISM_PER_TASK);

    private final EngineProperties properties;
    private final EngineSettingRepository repository;
    private final AuditLogRepository auditLogRepository;

    public EngineSettingsService(EngineProperties properties,
                                 EngineSettingRepository repository,
                                 AuditLogRepository auditLogRepository) {
        this.properties = properties;
        this.repository = repository;
        this.auditLogRepository = auditLogRepository;
    }

    /** 配置文件里的默认值（不做任何覆盖）。 */
    public EngineSettings defaults() {
        return new EngineSettings(
                properties.slotBudget(),
                properties.minFreeMemory(),
                properties.queueingEnabled(),
                properties.queueInterval(),
                properties.queueTimeout(),
                properties.maxParallelism());
    }

    /** 当前生效值：默认值 + 库里的覆盖。提交与排队判定都读它。 */
    public EngineSettings current() {
        return merge(repository.findAll());
    }

    /** 设置页需要的数据：生效值 + 默认值 + 哪些项被改过。 */
    public EngineSettingsView view() {
        Map<String, String> overrides = repository.findAll();
        EngineSettings effective = merge(overrides);
        Set<String> overridden = new LinkedHashSet<>();
        for (String key : EngineSettings.KEYS) {
            if (overrides.containsKey(key)) {
                overridden.add(key);
            }
        }
        EngineSettings d = defaults();
        return new EngineSettingsView(
                effective.slotBudget(),
                effective.minFreeMemoryMb(),
                effective.queueEnabled(),
                effective.queueIntervalSeconds(),
                effective.queueTimeoutSeconds(),
                effective.maxParallelismPerTask(),
                List.copyOf(overridden),
                new EngineSettingsDefaults(d.slotBudget(), d.minFreeMemoryMb(), d.queueEnabled(),
                        d.queueIntervalSeconds(), d.queueTimeoutSeconds(), d.maxParallelismPerTask()));
    }

    /**
     * 保存设置（全量语义）：写入与默认值不同的项，删除与默认值相同的项。
     *
     * @param actor 操作者（写入 engine_setting.updated_by 与审计）
     */
    @Transactional
    public EngineSettingsView update(UpdateEngineSettingsRequest request, String actor) {
        EngineSettings d = defaults();
        EngineSettings target = new EngineSettings(
                request.slotBudget(),
                request.minFreeMemoryMb(),
                request.queueEnabled(),
                request.queueIntervalSeconds(),
                request.queueTimeoutSeconds(),
                request.maxParallelismPerTask());

        Set<String> existing = new HashSet<>(repository.findAll().keySet());
        Instant now = Instant.now();
        List<String> changed = new ArrayList<>();

        apply(KEY_SLOT_BUDGET, slotBudgetText(target.slotBudget()), slotBudgetText(d.slotBudget()),
                existing, actor, now, changed);
        apply(KEY_MIN_FREE_MEMORY_MB, String.valueOf(target.minFreeMemoryMb()),
                String.valueOf(d.minFreeMemoryMb()), existing, actor, now, changed);
        apply(KEY_QUEUE_ENABLED, String.valueOf(target.queueEnabled()),
                String.valueOf(d.queueEnabled()), existing, actor, now, changed);
        apply(KEY_QUEUE_INTERVAL_SECONDS, String.valueOf(target.queueIntervalSeconds()),
                String.valueOf(d.queueIntervalSeconds()), existing, actor, now, changed);
        apply(KEY_QUEUE_TIMEOUT_SECONDS, String.valueOf(target.queueTimeoutSeconds()),
                String.valueOf(d.queueTimeoutSeconds()), existing, actor, now, changed);
        apply(KEY_MAX_PARALLELISM_PER_TASK, String.valueOf(target.maxParallelismPerTask()),
                String.valueOf(d.maxParallelismPerTask()), existing, actor, now, changed);

        auditLogRepository.record("ENGINE_SETTINGS_UPDATE", "engine", "settings", "changed=" + changed);
        log.info("引擎准入策略已更新 by={} changed={}", actor, changed);
        return view();
    }

    /** 与默认值相同 → 删覆盖；不同 → 写覆盖。 */
    private void apply(String key, String persisted, String defaultPersisted, Set<String> existing,
                       String actor, Instant now, List<String> changed) {
        if (Objects.equals(persisted, defaultPersisted)) {
            if (existing.remove(key)) {
                repository.delete(key);
                changed.add(key + "=默认");
            }
            return;
        }
        repository.upsert(key, persisted, actor, now);
        changed.add(key + "=" + (persisted.isBlank() ? "不限" : persisted));
    }

    /** slot 上限的持久化形式：null（不限）写成空串，避免和"没有这一行"混淆。 */
    private static String slotBudgetText(Integer slotBudget) {
        return slotBudget == null ? "" : String.valueOf(slotBudget);
    }

    // ------------------------------------------------------------------ 合并生效值

    private EngineSettings merge(Map<String, String> overrides) {
        EngineSettings d = defaults();
        warnUnknownKeys(overrides);

        Integer slotBudget = d.slotBudget();
        String rawSlotBudget = overrides.get(KEY_SLOT_BUDGET);
        if (rawSlotBudget != null) {
            // 空串 = 显式"不限制"
            slotBudget = rawSlotBudget.isBlank()
                    ? null
                    : parseIntOr(rawSlotBudget, KEY_SLOT_BUDGET, slotBudget);
        }
        long minFree = rawLong(overrides, KEY_MIN_FREE_MEMORY_MB, d.minFreeMemoryMb());
        boolean queueEnabled = rawBoolean(overrides, KEY_QUEUE_ENABLED, d.queueEnabled());
        int interval = rawInt(overrides, KEY_QUEUE_INTERVAL_SECONDS, d.queueIntervalSeconds());
        int timeout = rawInt(overrides, KEY_QUEUE_TIMEOUT_SECONDS, d.queueTimeoutSeconds());
        int maxParallelism = rawInt(overrides, KEY_MAX_PARALLELISM_PER_TASK, d.maxParallelismPerTask());

        return new EngineSettings(
                slotBudget,
                Math.max(0, minFree),
                queueEnabled,
                Math.max(1, interval),
                Math.max(0, timeout),
                Math.max(1, maxParallelism));
    }

    private void warnUnknownKeys(Map<String, String> overrides) {
        for (String key : overrides.keySet()) {
            if (!KNOWN_KEYS.contains(key)) {
                log.warn("engine_setting 中存在未知配置键 {}，已忽略（可能是旧版本遗留）", key);
            }
        }
    }

    private int rawInt(Map<String, String> overrides, String key, int fallback) {
        String raw = overrides.get(key);
        if (raw == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            log.warn("engine_setting.{} 的值 {} 不是整数，按默认值 {} 处理", key, raw, fallback);
            return fallback;
        }
    }

    private long rawLong(Map<String, String> overrides, String key, long fallback) {
        String raw = overrides.get(key);
        if (raw == null) {
            return fallback;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            log.warn("engine_setting.{} 的值 {} 不是整数，按默认值 {} 处理", key, raw, fallback);
            return fallback;
        }
    }

    private boolean rawBoolean(Map<String, String> overrides, String key, boolean fallback) {
        String raw = overrides.get(key);
        if (raw == null) {
            return fallback;
        }
        String value = raw.trim().toLowerCase();
        if ("true".equals(value) || "false".equals(value)) {
            return Boolean.parseBoolean(value);
        }
        log.warn("engine_setting.{} 的值 {} 不是布尔值，按默认值 {} 处理", key, raw, fallback);
        return fallback;
    }

    private Integer parseIntOr(String raw, String key, Integer fallback) {
        try {
            return Integer.valueOf(raw.trim());
        } catch (NumberFormatException e) {
            log.warn("engine_setting.{} 的值 {} 不是整数，按默认值 {} 处理", key, raw, fallback);
            return fallback;
        }
    }
}
