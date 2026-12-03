package com.dataark.server.reconcile;

import com.dataark.server.metadata.ColumnInfo;
import com.dataark.server.metadata.TableSchema;
import com.dataark.server.task.spec.ColumnMapping;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 核对前置的 schema 对比（B22）。
 *
 * <p>为什么需要它：核对只比**数据**。如果目标列是 {@code decimal(10,2)} 而源列是
 * {@code decimal(20,4)}，数据会被舍入/截断后再落地，此时「逐键核对」看到的是两边的
 * **已截断值**，很可能报「一致」—— 而实际已经丢了精度。这类问题只能靠比对表结构发现。
 *
 * <p>判定原则（这是本类的全部价值所在）：<b>只报「有风险」的差异，不报无害差异</b>。
 * 把 {@code int → bigint} 或 {@code varchar(64) → varchar(255)} 也报出来，
 * 只会让人习惯性忽略告警，等于没有告警。
 *
 * <p>三档判定：
 * <ol>
 *   <li>{@code ERROR}：会让核对失去意义——映射列在某一侧不存在，或类型族根本不同容不下；</li>
 *   <li>{@code WARNING}：同族但容量变窄（长度/精度/整数位），是否出问题取决于实际数据；</li>
 *   <li>不报：同族且容量不减少，或属于明确的加宽（{@code int → decimal}、{@code boolean → tinyint}）。</li>
 * </ol>
 *
 * <p>{@code ERROR} 会让核对结论变成「发现差异」，{@code WARNING} 只作为提示附在结论里 ——
 * 长度收窄在真实项目里太常见（源 {@code varchar(255)} 实际只存 20 字符），
 * 一律判失败会让这个功能被关掉。
 */
public final class SchemaComparator {

    private SchemaComparator() {
    }

    /** 严重级别。 */
    public enum Severity {
        /** 结构性不兼容：核对结果不可信，必须先修表结构。 */
        ERROR,
        /** 可能丢值：取决于实际数据长度/精度，需要人工判断。 */
        WARNING
    }

    /** 差异原因（稳定枚举，前端与文档按它做展示，不解析 message）。 */
    public enum Reason {
        MISSING_IN_SOURCE,
        MISSING_IN_SINK,
        TYPE_MISMATCH,
        PRECISION_LOSS
    }

    /**
     * 一条 schema 差异。
     *
     * @param columnName  映射里的**目标列名**（与核对其余部分口径一致）
     * @param sourceColumn 源列名
     * @param sinkColumn   目标列名
     * @param sourceType   源端类型原文（可能为 null，表示该侧无此列）
     * @param sinkType     目标端类型原文
     * @param message      可读说明（直接展示给用户）
     */
    public record Finding(
            Severity severity,
            Reason reason,
            String columnName,
            String sourceColumn,
            String sinkColumn,
            String sourceType,
            String sinkType,
            String message) {
    }

    /**
     * 对比映射列在两侧的实际结构。
     *
     * @param mappings     任务的列映射（源列 → 目标列）
     * @param sourceSchema 源表结构；为 {@code null} 表示读不到（调用方应据此提示"未做 schema 检查"）
     * @param sinkSchema   目标表结构；同上
     */
    public static List<Finding> compare(List<ColumnMapping> mappings,
                                        TableSchema sourceSchema,
                                        TableSchema sinkSchema) {
        if (sourceSchema == null || sinkSchema == null) {
            return List.of();
        }
        List<Finding> findings = new ArrayList<>();
        for (ColumnMapping mapping : mappings) {
            ColumnInfo source = find(sourceSchema, mapping.sourceColumn());
            ColumnInfo sink = find(sinkSchema, mapping.sinkColumn());
            String columnName = mapping.sinkColumn();
            if (source == null) {
                findings.add(new Finding(Severity.ERROR, Reason.MISSING_IN_SOURCE, columnName,
                        mapping.sourceColumn(), mapping.sinkColumn(), null, typeOf(sink),
                        "源表缺少列 " + mapping.sourceColumn() + "（映射里引用了它），核对无法进行"));
                continue;
            }
            if (sink == null) {
                findings.add(new Finding(Severity.ERROR, Reason.MISSING_IN_SINK, columnName,
                        mapping.sourceColumn(), mapping.sinkColumn(), source.dataType(), null,
                        "目标表缺少列 " + mapping.sinkColumn() + "（映射里引用了它），数据无法落地"));
                continue;
            }
            findings.addAll(compareColumn(columnName, mapping, source, sink));
        }
        return List.copyOf(findings);
    }

    private static List<Finding> compareColumn(String columnName, ColumnMapping mapping,
                                               ColumnInfo source, ColumnInfo sink) {
        ColumnType sourceType = ColumnType.parse(source.dataType());
        ColumnType sinkType = ColumnType.parse(sink.dataType());
        if (sourceType.family() != sinkType.family()) {
            if (sourceType.widensInto(sinkType.family())) {
                // 明确的加宽：int → decimal、boolean → tinyint，不丢值，不报
                return List.of();
            }
            return List.of(new Finding(Severity.ERROR, Reason.TYPE_MISMATCH, columnName,
                    mapping.sourceColumn(), mapping.sinkColumn(), source.dataType(), sink.dataType(),
                    "类型不兼容：源 " + source.dataType() + " → 目标 " + sink.dataType()
                            + "，两侧取值语义不同，核对结论不可信"));
        }
        String detail = sourceType.narrowingDetail(sinkType);
        if (detail == null) {
            return List.of();
        }
        return List.of(new Finding(Severity.WARNING, Reason.PRECISION_LOSS, columnName,
                mapping.sourceColumn(), mapping.sinkColumn(), source.dataType(), sink.dataType(),
                "目标列容量比源列窄（" + detail + "）：源 " + source.dataType()
                        + " → 目标 " + sink.dataType() + "，超长/高精度数据可能被截断或导入失败"));
    }

    private static ColumnInfo find(TableSchema schema, String columnName) {
        return schema.columns().stream()
                .filter(column -> column.name() != null && column.name().equalsIgnoreCase(columnName))
                .findFirst()
                .orElse(null);
    }

    private static String typeOf(ColumnInfo column) {
        return column == null ? null : column.dataType();
    }

    /** 类型族：只在「同族」内部比较容量，跨族一律按语义不同处理（明确加宽除外）。 */
    public enum Family {
        BOOLEAN, INTEGER, DECIMAL, FLOAT, STRING, DATETIME, BINARY, JSON, OTHER
    }

    /**
     * 解析后的列类型。
     *
     * @param family    类型族
     * @param length    字符串长度 / int 位宽 / 时间小数位（依族而定）
     * @param precision DECIMAL 总位数
     * @param scale     DECIMAL 小数位
     * @param raw       原文（用于消息）
     */
    public record ColumnType(Family family, Integer length, Integer precision, Integer scale, String raw) {

        /**
         * 从 {@code information_schema} 类型原文解析。
         *
         * <p>刻意宽松：解析失败一律归入 {@link Family#OTHER} 并保留原文，
         * 让「同族 OTHER 且参数未知」退化为「不报差异」——
         * 我们不认识的类型不应该制造假告警，但同族 unknown 之间也不做容量比较。
         */
        public static ColumnType parse(String dataType) {
            if (dataType == null || dataType.isBlank()) {
                return new ColumnType(Family.OTHER, null, null, null, dataType);
            }
            String raw = dataType.trim();
            String text = raw.toLowerCase(Locale.ROOT)
                    .replace(" unsigned", "")
                    .replace(" zerofill", "")
                    .trim();
            int paren = text.indexOf('(');
            String base = (paren >= 0 ? text.substring(0, paren) : text).trim();
            List<Integer> params = params(text, paren);

            return switch (base) {
                case "bool", "boolean" -> new ColumnType(Family.BOOLEAN, null, null, null, raw);
                case "bit" -> new ColumnType(Family.BOOLEAN, null, null, null, raw);
                case "tinyint" -> params.size() == 1 && params.get(0) == 1
                        // MySQL 用 tinyint(1) 表示布尔：按布尔处理，避免与 Doris 的 boolean 误报
                        ? new ColumnType(Family.BOOLEAN, null, null, null, raw)
                        : integer(1, raw);
                case "smallint" -> integer(2, raw);
                case "mediumint" -> integer(3, raw);
                case "int", "integer" -> integer(4, raw);
                case "bigint" -> integer(5, raw);
                // Doris 的 128 位整数：按"比 bigint 更宽"处理，避免 MySQL bigint → Doris largeint 误报
                case "largeint" -> integer(6, raw);
                // Doris 3.x 把 DECIMAL 报成 decimalv3(p, s)（实测 information_schema），
                // 不认识这个词就会与 MySQL 的 decimal 误判成"类型族不同"
                case "decimal", "numeric", "dec", "decimalv2", "decimalv3",
                        "decimal32", "decimal64", "decimal128", "decimal256" -> decimal(params, raw);
                case "float", "double", "real" -> new ColumnType(Family.FLOAT, null, null, null, raw);
                case "char", "varchar", "string", "text", "tinytext", "mediumtext", "longtext" ->
                        string(params, base, raw);
                // datev2/datetimev2 是 Doris 的新类型名（旧的 date/datetime 仍可能出现）
                case "date", "datetime", "timestamp", "time", "datev2", "datetimev2" ->
                        new ColumnType(Family.DATETIME,
                                params.isEmpty() ? 0 : params.get(0), null, null, raw);
                case "binary", "varbinary", "blob", "tinyblob", "mediumblob", "longblob" ->
                        new ColumnType(Family.BINARY,
                                params.isEmpty() ? null : params.get(0), null, null, raw);
                case "json", "jsonb" -> new ColumnType(Family.JSON, null, null, null, raw);
                default -> new ColumnType(Family.OTHER, null, null, null, raw);
            };
        }

        private static ColumnType integer(int rank, String raw) {
            return new ColumnType(Family.INTEGER, rank, null, null, raw);
        }

        private static ColumnType decimal(List<Integer> params, String raw) {
            Integer precision = params.isEmpty() ? null : params.get(0);
            Integer scale = params.size() < 2 ? (precision == null ? null : 0) : params.get(1);
            return new ColumnType(Family.DECIMAL, null, precision, scale, raw);
        }

        private static ColumnType string(List<Integer> params, String base, String raw) {
            // text 家族在 MySQL 里不带长度 → 用 null 表示「无上限」，比较时按最宽处理
            boolean unbounded = base.endsWith("text") || "string".equals(base);
            return new ColumnType(Family.STRING,
                    params.isEmpty() ? (unbounded ? null : null) : params.get(0), null, null, raw);
        }

        private static List<Integer> params(String text, int paren) {
            if (paren < 0 || !text.endsWith(")")) {
                return List.of();
            }
            String inside = text.substring(paren + 1, text.length() - 1);
            List<Integer> values = new ArrayList<>();
            for (String part : inside.split(",")) {
                try {
                    values.add(Integer.parseInt(part.trim()));
                } catch (NumberFormatException ignored) {
                    return List.of();
                }
            }
            return values;
        }

        /**
         * 跨族是否属于「明确加宽」（不丢值）。
         *
         * <p>只放行两条例外：{@code 整数 → decimal}、{@code 布尔 → 整数}。
         * 其余跨族组合（如 {@code bigint → varchar}、{@code varchar → int}）都按不兼容处理 ——
         * 它们要么丢精度，要么让排序/比较语义改变。
         */
        boolean widensInto(Family target) {
            return switch (family) {
                case INTEGER -> target == Family.DECIMAL || target == Family.FLOAT;
                case BOOLEAN -> target == Family.INTEGER || target == Family.DECIMAL;
                default -> false;
            };
        }

        /**
         * 同族内目标是否比源更窄；返回 null 表示不窄（不报）。
         *
         * @return 可读的收窄说明
         */
        String narrowingDetail(ColumnType sink) {
            return switch (family) {
                case INTEGER -> sink.length() != null && length() != null && sink.length() < length()
                        ? "整数位宽 " + length() + " → " + sink.length()
                        : null;
                case DECIMAL -> decimalNarrowing(sink);
                case STRING -> stringNarrowing(sink);
                case DATETIME -> sink.length() != null && length() != null && sink.length() < length()
                        ? "时间小数位 " + length() + " → " + sink.length()
                        : null;
                case BINARY -> sink.length() != null && length() != null && sink.length() < length()
                        ? "二进制长度 " + length() + " → " + sink.length()
                        : null;
                default -> null;
            };
        }

        private String decimalNarrowing(ColumnType sink) {
            if (precision() == null || sink.precision() == null) {
                return null;
            }
            int sourceScale = scale() == null ? 0 : scale();
            int sinkScale = sink.scale() == null ? 0 : sink.scale();
            int sourceIntegerDigits = precision() - sourceScale;
            int sinkIntegerDigits = sink.precision() - sinkScale;
            if (sinkScale < sourceScale) {
                return "小数位 " + sourceScale + " → " + sinkScale;
            }
            if (sinkIntegerDigits < sourceIntegerDigits) {
                return "整数位 " + sourceIntegerDigits + " → " + sinkIntegerDigits;
            }
            return null;
        }

        private String stringNarrowing(ColumnType sink) {
            // 源无上限（text）而目标有上限 → 一定有被截断的可能
            if (sink.length() != null && length() == null) {
                return "无长度上限 → " + sink.length();
            }
            if (sink.length() != null && length() != null && sink.length() < length()) {
                return "长度 " + length() + " → " + sink.length();
            }
            return null;
        }
    }
}
