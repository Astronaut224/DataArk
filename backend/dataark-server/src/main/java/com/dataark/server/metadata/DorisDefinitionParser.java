package com.dataark.server.metadata;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 解析 Doris {@code SHOW CREATE TABLE} 的 DDL，提取 Key 模型与分桶信息。
 *
 * <p>为什么解析 DDL：Doris 的 information_schema 不提供 Key 模型字段，
 * 而 Key 模型决定更新的语义（UNIQUE 表在缺少 Sequence Column 时可能乱序覆盖），
 * 必须在结构页展示。解析是纯函数，可用固定样例做单元测试。
 */
public final class DorisDefinitionParser {

    private static final Pattern KEY_TYPE =
            Pattern.compile("(?is)\\b(UNIQUE|DUPLICATE|AGGREGATE)\\s+KEY\\b");
    private static final Pattern KEY_COLUMNS = Pattern.compile(
            "(?is)\\b(?:UNIQUE|DUPLICATE|AGGREGATE)\\s+KEY\\s*\\(([^)]*)\\)");
    private static final Pattern DISTRIBUTION =
            Pattern.compile("(?is)DISTRIBUTED\\s+BY\\s+HASH\\s*\\(([^)]*)\\)");
    private static final Pattern BUCKETS = Pattern.compile("(?is)BUCKETS\\s+(\\d+)");
    private static final Pattern REPLICATION = Pattern.compile(
            "(?is)[\"']replication_num[\"']\\s*=\\s*[\"'](\\d+)[\"']");
    // B68：这两个布尔属性决定「DELETE 的影响行数能不能当删除行数用」。
    // 实测 Doris 3.1.4 的 SHOW CREATE TABLE 会把默认值也显式写出来（默认 true / false），
    // 所以「读不到」= 老版本或非 OLAP 表，按未知处理（见 DorisKeyModel 的说明）。
    private static final Pattern MERGE_ON_WRITE = Pattern.compile(
            "(?is)[\"']enable_unique_key_merge_on_write[\"']\\s*=\\s*[\"'](true|false)[\"']");
    private static final Pattern MOW_LIGHT_DELETE = Pattern.compile(
            "(?is)[\"']enable_mow_light_delete[\"']\\s*=\\s*[\"'](true|false)[\"']");
    private static final Pattern AGGREGATE_FUNCTION_SUFFIX =
            Pattern.compile("(?is)\\s+(SUM|MIN|MAX|REPLACE|REPLACE_IF_NOT_NULL|HLL_UNION|BITMAP_UNION)\\s*$");

    private DorisDefinitionParser() {
    }

    /** 解析失败或不是 OLAP 表（如视图）时返回空。 */
    public static Optional<DorisKeyModel> parse(String ddl) {
        if (ddl == null || ddl.isBlank()) {
            return Optional.empty();
        }
        Matcher typeMatcher = KEY_TYPE.matcher(ddl);
        if (!typeMatcher.find()) {
            return Optional.empty();
        }
        String keyType = typeMatcher.group(1).toUpperCase();

        List<String> keyColumns = new ArrayList<>();
        Matcher keyMatcher = KEY_COLUMNS.matcher(ddl);
        if (keyMatcher.find()) {
            keyColumns = splitColumns(keyMatcher.group(1));
        }

        List<String> distributionColumns = new ArrayList<>();
        Matcher distributionMatcher = DISTRIBUTION.matcher(ddl);
        if (distributionMatcher.find()) {
            distributionColumns = splitColumns(distributionMatcher.group(1));
        }

        Integer buckets = firstInt(BUCKETS.matcher(ddl));
        Integer replicationNum = firstInt(REPLICATION.matcher(ddl));
        Boolean mergeOnWrite = firstBoolean(MERGE_ON_WRITE.matcher(ddl));
        Boolean mowLightDelete = firstBoolean(MOW_LIGHT_DELETE.matcher(ddl));

        return Optional.of(new DorisKeyModel(keyType, keyColumns, distributionColumns, buckets, replicationNum,
                mergeOnWrite, mowLightDelete));
    }

    /** 列定义中可能带聚合函数后缀（如 {@code amount SUM}），这里只取列名。 */
    private static List<String> splitColumns(String raw) {
        List<String> columns = new ArrayList<>();
        for (String part : raw.split(",")) {
            String cleaned = AGGREGATE_FUNCTION_SUFFIX.matcher(part).replaceAll("").trim();
            cleaned = cleaned.replace("`", "").replace("\"", "").trim();
            if (!cleaned.isEmpty()) {
                columns.add(cleaned);
            }
        }
        return List.copyOf(columns);
    }

    private static Integer firstInt(Matcher matcher) {
        return matcher.find() ? Integer.valueOf(matcher.group(1)) : null;
    }

    /** 属性缺失返回 {@code null}（未知），不要退化成 false —— false 有明确语义（非 MoW）。 */
    private static Boolean firstBoolean(Matcher matcher) {
        return matcher.find() ? Boolean.valueOf(matcher.group(1)) : null;
    }
}
