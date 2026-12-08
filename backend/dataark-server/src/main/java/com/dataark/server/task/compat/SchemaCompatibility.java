package com.dataark.server.task.compat;

import com.dataark.server.metadata.ColumnInfo;
import com.dataark.server.metadata.DorisKeyModel;
import com.dataark.server.metadata.TableSchema;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 源表（MySQL）与目标表（Doris）的结构兼容性比对。
 *
 * <p>为什么需要：现场目标表是人工预先建的，最容易出的问题不是"跑起来报错"，而是
 * <ul>
 *   <li>目标表少列 → 写入时整批失败；</li>
 *   <li>目标列更窄（varchar(10) &lt; varchar(64)、bigint→int）→ 截断或溢出；</li>
 *   <li>目标不是 UNIQUE KEY 或 Key 列与源主键不一致 → 静默丢数/重复累加；</li>
 *   <li>源表没有主键 → CDC 的 UPDATE/DELETE 无法定位。</li>
 * </ul>
 * 这些都是**建任务时就能发现**的，不该等到提交后看 Flink 日志。
 *
 * <p>本类是纯函数：输入两侧 {@link TableSchema} 与列映射，输出问题清单，便于单测。
 */
public final class SchemaCompatibility {

    /** 严重级别：ERROR 表示「按这份配置同步一定会失败或一定错数据」。 */
    public enum Severity { ERROR, WARN, INFO }

    /**
     * @param code    稳定的机器可读编码（前端可据此分组/提示）
     * @param column  相关列（无列级指向时为 null）
     * @param message 中文可读原因 + 处理建议
     */
    public record Issue(Severity severity, String code, String column, String message) {
    }

    /**
     * @param ok 没有 ERROR 时为 true（WARN/INFO 不阻断保存，但必须让人看见）
     */
    public record Report(String sourceTable, String sinkTable, boolean ok, List<Issue> issues) {
    }

    /** 一列映射：源列 → 目标列。 */
    public record ColumnPair(String sourceColumn, String sinkColumn) {
    }

    private static final Map<String, Integer> INT_RANK = Map.of(
            "tinyint", 1, "smallint", 2, "mediumint", 3,
            "int", 4, "integer", 4, "bigint", 5, "largeint", 6);

    private static final Set<String> DECIMAL = Set.of("decimal", "numeric");
    private static final Set<String> STRING = Set.of("char", "varchar", "string", "text");
    private static final Set<String> TEXT = Set.of("tinytext", "text", "mediumtext", "longtext");

    private SchemaCompatibility() {
    }

    public static Report compare(TableSchema source, TableSchema sink, List<ColumnPair> columns) {
        List<Issue> issues = new ArrayList<>();
        Map<String, ColumnInfo> sourceByName = index(source.columns());
        Map<String, ColumnInfo> sinkByName = index(sink.columns());

        // 1) 源表主键：CDC 定位 UPDATE/DELETE、Doris 建 UNIQUE KEY 都依赖它
        List<String> sourceKeys = source.columns().stream()
                .filter(column -> "PRI".equalsIgnoreCase(column.columnKey()))
                .map(ColumnInfo::name)
                .toList();
        if (sourceKeys.isEmpty()) {
            issues.add(new Issue(Severity.ERROR, "SOURCE_NO_PRIMARY_KEY", null,
                    "源表没有主键：CDC 无法定位 UPDATE/DELETE，Doris 也无法建立 UNIQUE KEY"));
        }

        // 2) 目标 Key 模型与 Key 列
        DorisKeyModel keyModel = sink.keyModel();
        if (keyModel == null) {
            issues.add(new Issue(Severity.ERROR, "SINK_KEY_MODEL_UNKNOWN", null,
                    "无法解析目标表的 Key 模型（SHOW CREATE TABLE 解析失败）；请确认目标表是 Doris 表"));
        } else if (!"UNIQUE".equalsIgnoreCase(keyModel.type())) {
            issues.add(new Issue(Severity.ERROR, "SINK_NOT_UNIQUE_KEY", null,
                    "目标表是 " + keyModel.type() + " 模型：CDC 的更新/删除无法正确落库，重跑全量还会重复累加；"
                            + "应改建为 UNIQUE KEY 表"));
        } else if (!sourceKeys.isEmpty() && !sameIgnoreCase(keyModel.keyColumns(), sourceKeys)) {
            issues.add(new Issue(Severity.ERROR, "SINK_KEY_MISMATCH", null,
                    "目标表 Key 列 " + keyModel.keyColumns() + " 与源表主键 " + sourceKeys
                            + " 不一致：不同源行可能被当成同一行覆盖（静默丢数）"));
        }

        // 2.1) 删除行数口径（B68，2026-12-08 真实 Doris 3.1.4 实测）：
        //      非 MoW 或开了 enable_mow_light_delete 的表，DELETE 会真的删掉行但返回 0 影响行数。
        //      同步本身不受影响，只影响「修复多余键」的删除行数统计——平台已改用计数口径兜住，
        //      所以这里是 WARN（不阻断），不是 ERROR。仍然要让人看见：这类表迟早要重建。
        if (keyModel != null && "UNIQUE".equalsIgnoreCase(keyModel.type())
                && keyModel.deleteCountKnownUnreliable()) {
            String reason = Boolean.TRUE.equals(keyModel.mowLightDelete())
                    ? "开启了 enable_mow_light_delete（轻量删除）"
                    : "未启用 merge-on-write（enable_unique_key_merge_on_write=false）";
            issues.add(new Issue(Severity.WARN, "SINK_DELETE_COUNT_UNRELIABLE", null,
                    "目标表" + reason + "：Doris 的 DELETE 会真的删掉行，但返回的影响行数是 0。"
                            + "修复多余键时平台改用「删除前匹配行数」统计，数字依然正确；"
                            + "建议改建为 merge-on-write 且关闭 light delete 的表，让口径回到原生影响行数"));
        }

        // 3) 映射列逐列比对
        List<ColumnPair> mapped = (columns == null || columns.isEmpty())
                ? source.columns().stream()
                        .map(column -> new ColumnPair(column.name(), column.name()))
                        .toList()
                : columns;
        Set<String> mappedSink = new LinkedHashSet<>();
        for (ColumnPair pair : mapped) {
            String sourceName = pair.sourceColumn();
            String sinkName = pair.sinkColumn() == null || pair.sinkColumn().isBlank()
                    ? sourceName
                    : pair.sinkColumn();
            mappedSink.add(lower(sinkName));

            ColumnInfo src = sourceByName.get(lower(sourceName));
            if (src == null) {
                issues.add(new Issue(Severity.ERROR, "SOURCE_COLUMN_MISSING", sourceName,
                        "映射列 " + sourceName + " 在源表中不存在"));
                continue;
            }
            ColumnInfo dst = sinkByName.get(lower(sinkName));
            if (dst == null) {
                issues.add(new Issue(Severity.ERROR, "SINK_COLUMN_MISSING", sinkName,
                        "目标表缺少列 " + sinkName + "（源端 " + src.dataType() + "）；"
                                + "要么在 Doris 补列，要么取消这一列的映射"));
                continue;
            }
            String typeProblem = typeProblem(src, dst);
            if (typeProblem != null) {
                issues.add(new Issue(Severity.ERROR, "SINK_TYPE_MISMATCH", sinkName, typeProblem));
            }
            if (!dst.nullable() && src.nullable()) {
                issues.add(new Issue(Severity.WARN, "SINK_NOT_NULL", sinkName,
                        "目标列 " + sinkName + " 为 NOT NULL，但源端可为 NULL：遇到 NULL 行会被严格模式整批拒绝"));
            }
        }

        // 4) 目标表多余列：源端没有、也没被映射
        for (ColumnInfo dst : sink.columns()) {
            if (mappedSink.contains(lower(dst.name()))
                    || sourceByName.containsKey(lower(dst.name()))) {
                continue;
            }
            if (!dst.nullable() && (dst.defaultValue() == null || dst.defaultValue().isBlank())) {
                issues.add(new Issue(Severity.WARN, "SINK_EXTRA_NOT_NULL_NO_DEFAULT", dst.name(),
                        "目标列 " + dst.name() + " 在源端不存在，且 NOT NULL 无默认值：写入会失败"));
            } else {
                issues.add(new Issue(Severity.INFO, "SINK_EXTRA_COLUMN", dst.name(),
                        "目标列 " + dst.name() + " 源端没有，将保持默认值/NULL"));
            }
        }

        boolean ok = issues.stream().noneMatch(issue -> issue.severity() == Severity.ERROR);
        return new Report(source.table(), sink.table(), ok, List.copyOf(issues));
    }

    /**
     * 类型兼容性；返回 null 表示兼容，否则是中文原因。
     *
     * <p>只覆盖同步里"会静默出错"的几类：宽度收窄、精度下降、整数降档、Doris 没有的类型。
     */
    static String typeProblem(ColumnInfo source, ColumnInfo sink) {
        String sourceType = normalize(source.dataType());
        String sinkType = normalize(sink.dataType());
        String sourceBase = base(sourceType);
        String sinkBase = base(sinkType);

        Integer sourceRank = INT_RANK.get(sourceBase);
        if (sourceRank != null) {
            Integer sinkRank = INT_RANK.get(sinkBase);
            if (sinkRank == null) {
                return "源列 " + source.dataType() + " 需要整型目标列，而目标是 " + sink.dataType();
            }
            if (sinkRank < sourceRank) {
                return "目标列 " + sink.dataType() + " 比源列 " + source.dataType() + " 窄，数值会被截断";
            }
            if (sourceType.contains("unsigned") && sinkRank == sourceRank) {
                return "源列是无符号整数，目标同宽度有符号类型可能溢出（建议提升一档，或改用 BIGINT/LARGEINT）";
            }
            return null;
        }

        if (DECIMAL.contains(sourceBase)) {
            if (!DECIMAL.contains(sinkBase)) {
                return "源列 " + source.dataType() + " 需要 DECIMAL 目标列，而目标是 " + sink.dataType();
            }
            int[] src = precisionScale(sourceType);
            int[] dst = precisionScale(sinkType);
            if (dst[0] < src[0] || dst[1] < src[1]) {
                return "目标 DECIMAL 精度/小数位小于源列（" + source.dataType() + " → " + sink.dataType()
                        + "），可能四舍五入或溢出";
            }
            return null;
        }

        if (Set.of("float", "double", "real").contains(sourceBase)) {
            int sourceWidth = "float".equals(sourceBase) ? 1 : 2;
            int sinkWidth = "float".equals(sinkBase) ? 1 : ("double".equals(sinkBase) || "real".equals(sinkBase) ? 2 : -1);
            if (sinkWidth < 0) {
                return "源列 " + source.dataType() + " 需要浮点目标列，而目标是 " + sink.dataType();
            }
            if (sinkWidth < sourceWidth) {
                return "目标浮点精度低于源列（" + source.dataType() + " → " + sink.dataType() + "）";
            }
            return null;
        }

        if (Set.of("char", "varchar").contains(sourceBase)) {
            int sourceLength = length(sourceType);
            if (Set.of("char", "varchar").contains(sinkBase)) {
                int sinkLength = length(sinkType);
                if (sourceLength > 0 && sinkLength > 0 && sinkLength < sourceLength) {
                    return "目标列长度 " + sinkLength + " 小于源列 " + sourceLength + "，可能截断";
                }
                return null;
            }
            if (Set.of("string", "text").contains(sinkBase)) {
                return null;
            }
            return "源列 " + source.dataType() + " 需要字符串目标列，而目标是 " + sink.dataType();
        }

        if (TEXT.contains(sourceBase)) {
            if (Set.of("string", "text").contains(sinkBase)) {
                return null;
            }
            if (Set.of("char", "varchar").contains(sinkBase)) {
                return "源列 " + source.dataType() + " 是长文本，写入 " + sink.dataType()
                        + " 可能被截断（严格模式下整批失败）";
            }
            return "源列 " + source.dataType() + " 需要 STRING/TEXT 目标列，而目标是 " + sink.dataType();
        }

        if ("json".equals(sourceBase)) {
            if (Set.of("json", "jsonb", "string", "text", "varchar").contains(sinkBase)) {
                return null;
            }
            return "源列 JSON 需要 JSON/STRING 目标列，而目标是 " + sink.dataType();
        }

        if (Set.of("enum", "set").contains(sourceBase)) {
            return "源列 " + source.dataType() + " 的枚举/集合语义 Doris 不支持，需要先转成 VARCHAR/INT 再同步";
        }

        if ("date".equals(sourceBase)) {
            if (Set.of("date", "datetime").contains(sinkBase)) {
                return null;
            }
            return "源列 DATE 需要 DATE/DATETIME 目标列，而目标是 " + sink.dataType();
        }

        if (Set.of("datetime", "timestamp").contains(sourceBase)) {
            if (!"datetime".equals(sinkBase)) {
                return "源列 " + source.dataType() + " 需要 DATETIME 目标列，而目标是 " + sink.dataType();
            }
            int sourcePrecision = timePrecision(sourceType);
            int sinkPrecision = timePrecision(sinkType);
            if (sinkPrecision < sourcePrecision) {
                return "目标时间精度 (" + sinkPrecision + ") 低于源列 (" + sourcePrecision + ")，小数秒会被截断";
            }
            return null;
        }

        if (Set.of("time", "year").contains(sourceBase)) {
            return "Doris 没有 " + sourceBase.toUpperCase() + " 类型：需要先转成 STRING/INT 再同步";
        }

        if (sourceBase.startsWith("blob") || sourceBase.startsWith("binary")
                || "bit".equals(sourceBase) || "varbinary".equals(sourceBase)) {
            return "二进制类型（" + source.dataType() + "）需要先转成 STRING（hex/base64），否则无法直接同步";
        }

        // 未识别的类型不武断判死：交给小批量试跑发现
        return null;
    }

    private static Map<String, ColumnInfo> index(List<ColumnInfo> columns) {
        Map<String, ColumnInfo> map = new LinkedHashMap<>();
        for (ColumnInfo column : columns) {
            map.put(lower(column.name()), column);
        }
        return map;
    }

    private static boolean sameIgnoreCase(List<String> left, List<String> right) {
        if (left.size() != right.size()) {
            return false;
        }
        List<String> a = left.stream().map(SchemaCompatibility::lower).sorted().toList();
        List<String> b = right.stream().map(SchemaCompatibility::lower).sorted().toList();
        return a.equals(b);
    }

    private static String normalize(String dataType) {
        return dataType == null ? "" : dataType.toLowerCase(Locale.ROOT).trim();
    }

    private static String base(String type) {
        String value = type;
        int paren = value.indexOf('(');
        if (paren > 0) {
            value = value.substring(0, paren).trim();
        }
        if (value.endsWith("unsigned")) {
            value = value.substring(0, value.length() - "unsigned".length()).trim();
        }
        return value;
    }

    private static int length(String type) {
        int open = type.indexOf('(');
        int close = type.indexOf(')');
        if (open < 0 || close <= open) {
            return -1;
        }
        try {
            return Integer.parseInt(type.substring(open + 1, close).trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static int[] precisionScale(String type) {
        int open = type.indexOf('(');
        int close = type.indexOf(')');
        if (open < 0 || close <= open) {
            return new int[] {0, 0};
        }
        String[] parts = type.substring(open + 1, close).split(",");
        try {
            int precision = Integer.parseInt(parts[0].trim());
            int scale = parts.length > 1 ? Integer.parseInt(parts[1].trim()) : 0;
            return new int[] {precision, scale};
        } catch (NumberFormatException e) {
            return new int[] {0, 0};
        }
    }

    private static int timePrecision(String type) {
        int open = type.indexOf('(');
        int close = type.indexOf(')');
        if (open < 0 || close <= open) {
            return 0;
        }
        try {
            return Integer.parseInt(type.substring(open + 1, close).trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String lower(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }
}
