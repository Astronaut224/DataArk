package com.dataark.engine.spec;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * TaskSpec 静态校验。
 *
 * <p>原则：
 * <ul>
 *   <li>在生成 YAML 之前拦住明显错误，避免把非法配置提交给集群；</li>
 *   <li>标识符白名单校验，YAML 键值均按需加引号，不做字符串拼接 SQL；</li>
 *   <li>一次返回全部问题（见 {@link TaskSpecException#problems()}）。</li>
 * </ul>
 */
public final class TaskSpecValidator {

    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9_$]{1,64}");
    private static final Pattern QUALIFIED_TABLE =
            Pattern.compile("[A-Za-z0-9_$]{1,64}\\.[A-Za-z0-9_$]{1,64}");
    private static final Pattern HOST_PORT = Pattern.compile("[A-Za-z0-9.-]{1,253}:\\d{1,5}");
    private static final Pattern SERVER_ID = Pattern.compile("\\d{1,10}(-\\d{1,10})?");
    private static final Pattern JDBC_PROPERTY_KEY = Pattern.compile("[A-Za-z0-9_.-]{1,64}");
    private static final Set<String> SCHEMA_BEHAVIORS = Set.of("evolve", "lenient", "ignore", "exception");

    /** Debezium MySQL 支持的快照加锁模式；平台只暴露 {@code none}，其余留给审计兼容。 */
    private static final Set<String> SNAPSHOT_LOCKING_MODES =
            Set.of("none", "minimal", "minimal_percona", "extended");

    private TaskSpecValidator() {
    }

    public static void validate(TaskSpec spec) {
        List<String> problems = new ArrayList<>();
        if (spec == null) {
            throw new TaskSpecException(List.of("TaskSpec 不能为空"));
        }

        requireText(problems, spec.name(), "pipeline 名称", 128);
        if (spec.name() != null && (spec.name().contains("\n") || spec.name().contains("\r"))) {
            problems.add("pipeline 名称不能包含换行");
        }
        if (spec.parallelism() < 1 || spec.parallelism() > 128) {
            problems.add("parallelism 必须在 1-128 之间");
        }
        if (spec.schemaChangeBehavior() != null && !SCHEMA_BEHAVIORS.contains(spec.schemaChangeBehavior())) {
            problems.add("schema.change.behavior 只允许 " + String.join(" / ", SCHEMA_BEHAVIORS));
        }

        validateSource(problems, spec.source());
        validateSink(problems, spec.sink());
        validateRoutes(problems, spec);
        validateTransforms(problems, spec);
        validateSequenceColumn(problems, spec);

        if (!problems.isEmpty()) {
            throw new TaskSpecException(problems);
        }
    }

    private static void validateSource(List<String> problems, MySqlSource source) {
        if (source == null) {
            problems.add("source 不能为空");
            return;
        }
        requireText(problems, source.hostname(), "source.hostname", 253);
        if (source.port() < 1 || source.port() > 65535) {
            problems.add("source.port 必须在 1-65535 之间");
        }
        requireIdentifier(problems, source.database(), "source.database");
        requireText(problems, source.username(), "source.username", 128);
        if (source.password() == null) {
            problems.add("source.password 不能为空（暂无密码的数据源不能提交任务）");
        }
        if (source.tables() == null || source.tables().isEmpty()) {
            problems.add("source.tables 至少需要一张表");
        } else {
            for (String table : source.tables()) {
                if (table == null || !QUALIFIED_TABLE.matcher(table).matches()) {
                    problems.add("source.tables 元素必须是 db.table 形式：" + table);
                } else if (source.database() != null && !table.startsWith(source.database() + ".")) {
                    problems.add("source.tables 只允许当前数据源的库 " + source.database() + "：" + table);
                }
            }
        }
        if (source.serverId() == null || !SERVER_ID.matcher(source.serverId()).matches()) {
            problems.add("source.server-id 形如 5400-5404（只允许数字与单个连字符）");
        }
        requireText(problems, source.serverTimeZone(), "source.server-time-zone", 64);
        if (source.snapshotLockingMode() != null && !source.snapshotLockingMode().isBlank()
                && !SNAPSHOT_LOCKING_MODES.contains(source.snapshotLockingMode().trim())) {
            problems.add("source.snapshot.locking.mode 只允许 "
                    + String.join(" / ", SNAPSHOT_LOCKING_MODES) + "（留空表示用连接器默认值）");
        }
        source.jdbcProperties().forEach((key, value) -> {
            if (key == null || !JDBC_PROPERTY_KEY.matcher(key).matches()) {
                problems.add("source.jdbc.properties 键只允许字母、数字、下划线、点、连字符：" + key);
            }
            if (value == null) {
                problems.add("source.jdbc.properties 值不能为空：" + key);
            }
        });
    }

    private static void validateSink(List<String> problems, DorisSink sink) {
        if (sink == null) {
            problems.add("sink 不能为空");
            return;
        }
        if (sink.fenodes() == null || sink.fenodes().isEmpty()) {
            problems.add("sink.fenodes 至少需要一个 FE 地址");
        } else {
            for (String fenode : sink.fenodes()) {
                if (fenode == null || !HOST_PORT.matcher(fenode).matches()) {
                    problems.add("sink.fenodes 元素必须是 host:port 形式：" + fenode);
                }
            }
        }
        requireText(problems, sink.username(), "sink.username", 128);
        if (sink.password() == null) {
            problems.add("sink.password 不能为空（Doris 账号必须提供密码）");
        }
        requireIdentifier(problems, sink.database(), "sink.database");
        if (sink.replicationNum() < 1 || sink.replicationNum() > 10) {
            problems.add("sink.replication_num 必须在 1-10 之间（单机 Doris 使用 1）");
        }
        // B05：sequence 列决定「乱序写入是否回退」，必须先保证它是合法标识符
        if (sink.sequenceColumn() != null && !sink.sequenceColumn().isBlank()) {
            requireIdentifier(problems, sink.sequenceColumn().trim(), "sink.sequenceColumn");
        }
    }

    /**
     * B05：sequence 列必须是**实际写入 Doris 的目标列**。
     *
     * <p>否则建表属性指向一个不存在的列，Doris 的比较逻辑用不上，
     * 「迟到的旧值不覆盖新值」的保护会静默失效——这比报错更危险，因此提前拦住。
     */
    private static void validateSequenceColumn(List<String> problems, TaskSpec spec) {
        DorisSink sink = spec.sink();
        if (sink == null || sink.sequenceColumn() == null || sink.sequenceColumn().isBlank()) {
            return;
        }
        String column = sink.sequenceColumn().trim();
        if (!IDENTIFIER.matcher(column).matches()) {
            return; // 格式问题已在 validateSink 报告
        }
        // 是否"实际写入"要按三种情况判断：
        //   1) 有显式列投影 → 必须在投影里；
        //   2) transform 存在但 columns 为空 → **全列直通**，该列会被写（不是没映射）；
        //   3) 完全没有 transform（纯直通任务）→ 同上。
        // 2026-12-11 真机踩到：全列直通 + sequence 列被误判"不在映射里"而拒绝提交，
        // 而这类任务恰恰是最常见的配置。
        List<TableTransform> transforms = spec.transforms() == null ? List.of() : spec.transforms();
        boolean passthrough = transforms.isEmpty()
                || transforms.stream().anyMatch(transform -> transform.columns().isEmpty());
        boolean mapped = passthrough || transforms.stream()
                .filter(transform -> transform.columns() != null)
                .flatMap(transform -> transform.columns().stream())
                .anyMatch(projection -> column.equals(projection.sinkColumn()));
        if (!mapped) {
            problems.add("sink.sequenceColumn=" + column
                    + " 不在字段映射的目标列里（Doris 收不到该列，乱序保护会失效）");
        }
    }

    private static void validateRoutes(List<String> problems, TaskSpec spec) {
        List<TableRoute> routes = spec.routes();
        if (routes == null || routes.isEmpty()) {
            return;
        }
        Set<String> sinkTables = new HashSet<>();
        Set<String> sourceTables = new HashSet<>();
        for (TableRoute route : routes) {
            if (route == null) {
                problems.add("routes 不能包含空元素");
                continue;
            }
            if (route.sourceTable() == null || !QUALIFIED_TABLE.matcher(route.sourceTable()).matches()) {
                problems.add("route.source-table 必须是 db.table：" + route.sourceTable());
            }
            if (route.sinkTable() == null || !QUALIFIED_TABLE.matcher(route.sinkTable()).matches()) {
                problems.add("route.sink-table 必须是 db.table：" + route.sinkTable());
            }
            if (route.sourceTable() != null && !sourceTables.add(route.sourceTable())) {
                problems.add("route.source-table 重复：" + route.sourceTable());
            }
            if (route.sinkTable() != null && !sinkTables.add(route.sinkTable())) {
                problems.add("route.sink-table 重复（同一目标表被多个源表写入会造成覆盖）：" + route.sinkTable());
            }
        }
        if (spec.source() != null && spec.source().tables() != null) {
            for (String table : spec.source().tables()) {
                boolean routed = routes.stream().anyMatch(route -> table.equals(route.sourceTable()));
                if (!routed) {
                    problems.add("source.tables 中的表缺少 route：" + table);
                }
            }
        }
    }

    private static void validateTransforms(List<String> problems, TaskSpec spec) {
        List<TableTransform> transforms = spec.transforms();
        if (transforms == null || transforms.isEmpty()) {
            return;
        }
        Set<String> seenTables = new HashSet<>();
        for (TableTransform transform : transforms) {
            if (transform == null || transform.sourceTable() == null
                    || !QUALIFIED_TABLE.matcher(transform.sourceTable()).matches()) {
                problems.add("transform.source-table 必须是 db.table：" + (transform == null ? "null" : transform.sourceTable()));
                continue;
            }
            if (!seenTables.add(transform.sourceTable())) {
                problems.add("transform.source-table 重复：" + transform.sourceTable());
            }
            if (spec.source() != null && spec.source().tables() != null
                    && !spec.source().tables().contains(transform.sourceTable())) {
                problems.add("transform.source-table 不在 source.tables 中：" + transform.sourceTable());
            }
            // P2：允许"只做过滤、不改列"的表（columns 为空但 filter 存在）
            boolean onlyFilter = (transform.columns() == null || transform.columns().isEmpty())
                    && transform.filter() != null;
            if ((transform.columns() == null || transform.columns().isEmpty()) && !onlyFilter) {
                problems.add("transform 的列映射不能为空：" + transform.sourceTable());
                continue;
            }
            Set<String> sourceColumns = new HashSet<>();
            Set<String> sinkColumns = new HashSet<>();
            for (ColumnProjection column : transform.columns() == null ? List.<ColumnProjection>of() : transform.columns()) {
                if (column == null || column.sourceColumn() == null
                        || !IDENTIFIER.matcher(column.sourceColumn()).matches()) {
                    problems.add("列名不合法（" + transform.sourceTable() + "）："
                            + (column == null ? "null" : column.sourceColumn()));
                    continue;
                }
                if (column.sinkColumn() == null || !IDENTIFIER.matcher(column.sinkColumn()).matches()) {
                    problems.add("目标列名不合法（" + transform.sourceTable() + "）：" + column.sinkColumn());
                    continue;
                }
                if (!sourceColumns.add(column.sourceColumn())) {
                    problems.add("源列重复（" + transform.sourceTable() + "）：" + column.sourceColumn());
                }
                if (!sinkColumns.add(column.sinkColumn())) {
                    problems.add("目标列重复（" + transform.sourceTable() + "）：" + column.sinkColumn());
                }
            }
            // P2：计算列的目标列同样要过标识符白名单与重复校验（与字段映射共用命名空间）
            for (ComputedColumn column : transform.computedColumns() == null
                    ? List.<ComputedColumn>of() : transform.computedColumns()) {
                if (column.sinkColumn() == null || !IDENTIFIER.matcher(column.sinkColumn()).matches()) {
                    problems.add("计算列的目标列名不合法（" + transform.sourceTable() + "）：" + column.sinkColumn());
                    continue;
                }
                if (!sinkColumns.add(column.sinkColumn())) {
                    problems.add("目标列重复（字段映射与计算列不能同名列，"
                            + transform.sourceTable() + "）：" + column.sinkColumn());
                }
            }
            if (transform.filter() != null && transform.filter().isBlank()) {
                problems.add("filter 不能为空白字符串（不需要过滤时请留空）：" + transform.sourceTable());
            }
        }
    }

    private static void requireText(List<String> problems, String value, String label, int maxLength) {
        if (value == null || value.isBlank()) {
            problems.add(label + " 不能为空");
        } else if (value.length() > maxLength) {
            problems.add(label + " 长度不能超过 " + maxLength);
        }
    }

    private static void requireIdentifier(List<String> problems, String value, String label) {
        if (value == null || !IDENTIFIER.matcher(value).matches()) {
            problems.add(label + " 只允许字母、数字、下划线、$，长度 1-64");
        }
    }
}
