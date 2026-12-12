package com.dataark.server.backfill;

import com.dataark.server.metadata.SqlIdentifiers;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;

/**
 * 补数分片规划器（纯函数）。
 *
 * <p>设计要点：
 * <ul>
 *   <li>**分片不重叠、完整覆盖**：TIME 用严格左闭右开区间，最后一个分片的右边界精确等于 end；
 *       KEY 用 {@code start + width*i/n} 计算边界，避免整除误差导致漏行；</li>
 *   <li>**注入防护**：列名先过 {@link SqlIdentifiers#requireIdentifier}，字面量由
 *       {@link LocalDateTime}/{@code long} 生成，用户字符串永不进入 predicate；</li>
 *   <li>**可复现**：同样的输入必然得到同样的分片（无随机、无当前时间参与）。</li>
 * </ul>
 */
public final class BackfillPlanner {

    /** 分片数上限：避免一次规划出上万条记录把库和调度压垮。 */
    public static final int MAX_SHARDS = 256;

    /** 固定到秒：{@code LocalDateTime.toString()} 会省略 :00 秒，导致边界字面量不一致。 */
    private static final DateTimeFormatter PREDICATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    private BackfillPlanner() {
    }

    /** 规划入口。 */
    public static List<BackfillShardPlan> plan(BackfillMode mode, String column, String start, String end, int shardCount) {
        SqlIdentifiers.requireIdentifier(column, "分片列");
        if (shardCount < 1 || shardCount > MAX_SHARDS) {
            throw new IllegalArgumentException("分片数必须在 1-" + MAX_SHARDS + " 之间");
        }
        return switch (mode) {
            case TIME -> planByTime(column, start, end, shardCount);
            case KEY -> planByKey(column, start, end, shardCount);
            // KEYS 模式由 planKeys 单独入口规划（需要键列表而不是起止值）
            case KEYS -> throw new IllegalArgumentException("KEYS 模式请使用 planKeys");
        };
    }

    /** 单个分片内最多多少个键：IN 列表过长会拖慢源库，也容易撞上 SQL 长度限制。 */
    public static final int MAX_KEYS_PER_SHARD = 500;
    /** 一次按差异键补数最多处理多少个键。 */
    public static final int MAX_KEYS_TOTAL = 5000;

    /**
     * 按差异键列表规划分片（B20 补数联动）。
     *
     * <p>注入防护：键值**先解析为 long**，再用 {@link #keysPredicate} 生成字面量，
     * 因此用户/数据库里的字符串永远不会进入 predicate（不使用任何转义通道）。
     *
     * @param keys 差异键（十进制整数字符串），会去重并保持顺序
     */
    public static List<BackfillShardPlan> planKeys(String column, List<String> keys) {
        SqlIdentifiers.requireIdentifier(column, "分片列");
        if (keys == null || keys.isEmpty()) {
            throw new IllegalArgumentException("差异键列表不能为空");
        }
        java.util.LinkedHashSet<Long> unique = new java.util.LinkedHashSet<>();
        for (String raw : keys) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            try {
                unique.add(Long.parseLong(raw.trim()));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("按差异键补数只支持整数主键，无法解析：" + raw);
            }
        }
        if (unique.isEmpty()) {
            throw new IllegalArgumentException("差异键列表不能为空");
        }
        if (unique.size() > MAX_KEYS_TOTAL) {
            throw new IllegalArgumentException("一次按差异键补数最多 " + MAX_KEYS_TOTAL
                    + " 个键（本次 " + unique.size() + "），请先用区间补数缩小范围");
        }
        List<Long> ordered = new java.util.ArrayList<>(unique);
        int shardCount = Math.max(1, (ordered.size() + MAX_KEYS_PER_SHARD - 1) / MAX_KEYS_PER_SHARD);
        List<BackfillShardPlan> plans = new ArrayList<>(shardCount);
        for (int i = 0; i < shardCount; i++) {
            int from = i * MAX_KEYS_PER_SHARD;
            int to = Math.min(ordered.size(), from + MAX_KEYS_PER_SHARD);
            plans.add(new BackfillShardPlan(i, keysPredicate(column, ordered.subList(from, to))));
        }
        return List.copyOf(plans);
    }

    /** {@code col IN (1, 2, 3)}；值全部来自 long，不存在拼接注入。 */
    static String keysPredicate(String column, List<Long> keys) {
        StringBuilder predicate = new StringBuilder(column).append(" IN (");
        for (int i = 0; i < keys.size(); i++) {
            if (i > 0) {
                predicate.append(", ");
            }
            predicate.append(keys.get(i));
        }
        return predicate.append(')').toString();
    }

    private static List<BackfillShardPlan> planByTime(String column, String start, String end, int shardCount) {
        LocalDateTime from = parseTime(start, "开始时间");
        LocalDateTime to = parseTime(end, "结束时间");
        if (!from.isBefore(to)) {
            throw new IllegalArgumentException("开始时间必须早于结束时间");
        }

        long totalSeconds = Duration.between(from, to).getSeconds();
        List<BackfillShardPlan> plans = new ArrayList<>(shardCount);
        for (int i = 0; i < shardCount; i++) {
            // 用「总秒数 * i / n」计算边界，最后一片强制收口到 to，避免累计误差
            LocalDateTime shardStart = i == 0 ? from : from.plusSeconds(totalSeconds * i / shardCount);
            LocalDateTime shardEnd = i == shardCount - 1 ? to : from.plusSeconds(totalSeconds * (i + 1) / shardCount);
            if (!shardStart.isBefore(shardEnd)) {
                throw new IllegalArgumentException(
                        "分片数过多：时间区间只有 " + totalSeconds + " 秒，无法切成 " + shardCount + " 片");
            }
            plans.add(new BackfillShardPlan(i, timePredicate(column, shardStart, shardEnd)));
        }
        return List.copyOf(plans);
    }

    private static List<BackfillShardPlan> planByKey(String column, String start, String end, int shardCount) {
        long from = parseKey(start, "起始主键");
        // 2026-12-12 修正：**用户输入的结束主键是"包含"的**，而内部谓词是左闭右开 `< end`。
        // 以前这里直接把用户值当内部上界，结果每个区间都漏掉上界那一行——
        // 实测（1000 万表，三组区间）平台 sourceKeys 恒比 SQL 的 BETWEEN 少 1：
        //   [1,1001] 998 vs 999、[1,1000] 997 vs 998、[9999001,9999999] 996 vs 997。
        // 影响：区间拼接补数/核对会**静默漏掉每段上界那一行**（少补数据，不报错）。
        // 现在统一 +1 转成内部开区间；多覆盖一行是幂等安全的，少覆盖才是危险的。
        long toExclusive = parseKey(end, "结束主键") + 1;
        if (from >= toExclusive) {
            throw new IllegalArgumentException("起始主键必须小于结束主键");
        }
        long to = toExclusive;

        long width = to - from;
        if (width < shardCount) {
            throw new IllegalArgumentException(
                    "分片数过多：主键区间只有 " + width + " 个取值，无法切成 " + shardCount + " 片");
        }

        List<BackfillShardPlan> plans = new ArrayList<>(shardCount);
        for (int i = 0; i < shardCount; i++) {
            long shardStart = from + width * i / shardCount;
            // 最后一片收口到 to，确保覆盖完整
            long shardEnd = i == shardCount - 1 ? to : from + width * (i + 1) / shardCount;
            plans.add(new BackfillShardPlan(i, keyPredicate(column, shardStart, shardEnd)));
        }
        return List.copyOf(plans);
    }

    /** {@code col >= 'start' AND col < 'end'}；时间统一用 ISO-LOCAL 字面量。 */
    static String timePredicate(String column, LocalDateTime start, LocalDateTime end) {
        return column + " >= '" + start.format(PREDICATE_TIME) + "' AND "
                + column + " < '" + end.format(PREDICATE_TIME) + "'";
    }

    static String keyPredicate(String column, long start, long end) {
        return column + " >= " + start + " AND " + column + " < " + end;
    }

    static LocalDateTime parseTime(String value, String label) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(label + "不能为空");
        }
        try {
            return LocalDateTime.parse(value.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(
                    label + "格式必须是 ISO（如 2026-01-01T00:00:00）：" + value);
        }
    }

    static long parseKey(String value, String label) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(label + "不能为空");
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(label + "必须是整数：" + value);
        }
    }
}
