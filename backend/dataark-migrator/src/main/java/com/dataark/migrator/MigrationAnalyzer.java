package com.dataark.migrator;

import com.dataark.migrator.KettleModel.Connection;
import com.dataark.migrator.KettleModel.FieldMap;
import com.dataark.migrator.KettleModel.Hop;
import com.dataark.migrator.KettleModel.KettleFile;
import com.dataark.migrator.KettleModel.Step;
import com.dataark.migrator.MigrationReport.ColumnMappingDraft;
import com.dataark.migrator.MigrationReport.StepReport;
import com.dataark.migrator.MigrationReport.TableMappingDraft;
import com.dataark.migrator.MigrationReport.TaskSpecDraft;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 迁移分析：把 Kettle 文件转成「迁移报告 + TaskSpec 草稿」。
 *
 * <p>设计原则（对齐 AGENTS.md「不做假功能」）：
 * <ul>
 *   <li><b>支持的才转换</b>：只把 TableInput → TableOutput/InsertUpdate 这条最常见的
 *       库到库链路转成 TaskSpec；其它步骤一律标 {@code UNSUPPORTED} 并说明原因；</li>
 *   <li><b>不确定就说不确定</b>：SQL 里出现 JOIN/子查询/通配符列时，不猜列，明确写「需人工确认」；</li>
 *   <li><b>草稿不是任务</b>：产出的是建议值，用户确认后走正常建任务流程（含校验与版本化）。</li>
 * </ul>
 */
public final class MigrationAnalyzer {

    /** Kettle 步骤类型 → 是否可迁移。未列出的类型一律视为不支持。 */
    private static final Set<String> SUPPORTED_STEPS = Set.of(
            "TableInput", "TableOutput", "InsertUpdate", "Update", "SelectValues", "Dummy",
            // 现场大量在用 Doris Stream Loader 插件（2026-11-30 用真实文件确认）
            "DorisStreamLoaderStep", "DorisSink", "DorisStreamLoad");

    /** 极简 SELECT 解析：仅识别 {@code SELECT a, b FROM db.table}，不做通用 SQL 解析。 */
    private static final Pattern SIMPLE_SELECT = Pattern.compile(
            "(?is)^\\s*select\\s+(.+?)\\s+from\\s+([`\"\\w$.]+)\\s*(?:where\\b.*)?$");

    private static final Pattern TABLE_NAME = Pattern.compile("[`\"]?([\\w$]+)[`\"]?");

    /** 拆 FROM：`select <列> from <表> [别名] <余下>`；别名可能是关键字，需再判。 */
    private static final Pattern SELECT_WITH_FROM = Pattern.compile(
            "(?is)^\\s*select\\s+(.+?)\\s+from\\s+([`\"\\w$.]+)(?:\\s+(?:as\\s+)?([A-Za-z_][\\w$]*))?(.*)$");

    /** FROM 后面这些词是子句关键字，不是表别名。 */
    private static final Set<String> CLAUSE_KEYWORDS = Set.of(
            "where", "join", "left", "right", "inner", "outer", "full", "cross", "on", "group",
            "order", "limit", "having", "union", "straight_join", "use", "force", "ignore");

    /** {@code expr AS 别名} / {@code expr 别名} 里的别名。 */
    private static final Pattern AS_ALIAS = Pattern.compile(
            "(?i)\\bas\\s+(`[^`]+`|\"[^\"]+\"|[A-Za-z_][A-Za-z0-9_$]*)");

    /** 裸列名：`col`、`t.col`、反引号/双引号包裹的同样写法。 */
    private static final Pattern PLAIN_COLUMN = Pattern.compile(
            "^[`\"]?[A-Za-z_][A-Za-z0-9_$]*[`\"]?(?:\\s*\\.\\s*[`\"]?[A-Za-z_][A-Za-z0-9_$]*[`\"]?)*$");

    /** 是否含 FROM 子句（判定"常量/参数查询"用）。 */
    private static final Pattern HAS_FROM = Pattern.compile("(?i)\\bfrom\\b");

    /** 「别名.」前缀（用于判断某列是否来自关联表）。 */
    private static final Pattern QUALIFIED = Pattern.compile(
            "(?i)\\b([A-Za-z_][A-Za-z0-9_$]*)\\s*\\.");

    /** 标识符：反引号/双引号包裹或裸词。 */
    private static final Pattern IDENTIFIER = Pattern.compile("`([^`]+)`|\"([^\"]+)\"|\\b([A-Za-z_][A-Za-z0-9_$]*)\\b");

    private MigrationAnalyzer() {
    }

    /**
     * 分析一个 Kettle 文件。
     *
     * @param fileName 原始文件名（报告里要能对上）
     */
    public static MigrationReport analyze(String fileName, KettleFile file) {
        List<StepReport> steps = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        for (Step step : file.steps()) {
            boolean supported = SUPPORTED_STEPS.contains(step.type());
            steps.add(new StepReport(step.name(), step.type(), supported, supported ? null : unsupportedReason(step)));
        }

        if (file.kind() == KettleModel.Kind.JOB) {
            warnings.add("这是作业（KJB），本平台不迁移作业编排；报告只列出其条目，"
                    + "请对其中的转换（.ktr）单独上传");
        }

        // B25：按跳线连通分量拆分，而不是"取第一个输入配第一个输出"
        List<TableMappingDraft> tables = new ArrayList<>();
        for (List<Step> group : partitionByHops(file, warnings)) {
            tables.addAll(mappingsOf(group, warnings));
        }
        if (tables.size() > 1) {
            warnings.add("该文件含 " + tables.size() + " 条独立的表链路，已拆成 "
                    + tables.size() + " 条表映射；平台一个任务对应一张表，"
                    + "请在平台按映射分别建任务（或分批迁移）");
        }

        TaskSpecDraft draft = buildDraft(file, tables);
        if (draft.tables().isEmpty()) {
            warnings.add("未能从该文件推断出可迁移的表链路（缺少 TableInput/写入步骤，或 SQL 过于复杂），"
                    + "请人工建任务");
        }
        if (file.kind() == KettleModel.Kind.TRANSFORMATION && file.steps().isEmpty()) {
            warnings.add("转换里没有任何步骤，文件可能不完整");
        }

        return new MigrationReport(
                fileName,
                file.name(),
                file.kind() == KettleModel.Kind.JOB ? "JOB" : "TRANSFORMATION",
                file.steps().size(),
                List.copyOf(steps),
                List.copyOf(tables),
                List.copyOf(warnings),
                draft);
    }

    private static String unsupportedReason(Step step) {
        String type = step.type() == null ? "" : step.type();
        if (type.contains("JavaScript") || type.contains("Script")) {
            return "脚本步骤不迁移（平台禁止执行上传文件中的脚本代码）";
        }
        if (type.contains("Shell") || type.contains("Exec")) {
            return "外部命令步骤不迁移（平台不执行上传文件中的命令）";
        }
        if (type.contains("HTTP") || type.contains("Rest") || type.contains("REST")) {
            return "外部调用步骤不迁移（避免 SSRF 与不可控依赖）";
        }
        if (type.contains("Table")) {
            return "该表类步骤语义未覆盖（当前只支持 TableInput / TableOutput / InsertUpdate）";
        }
        return "平台暂不支持该步骤类型";
    }

    private static TableMappingDraft buildMapping(Step input, Step output, List<String> warnings) {
        if (input == null || output == null) {
            return null;
        }
        SelectShape shape = parseSelect(input);
        String sourceTable = shape.table();
        String sinkTable = blankToNull(output.table());
        if (sinkTable == null) {
            warnings.add("写入步骤 " + output.name() + " 没有表名，无法生成目标表");
        }
        if (shape.unsupported()) {
            warnings.add("TableInput " + input.name() + " 的 SQL 含 UNION/子查询或通配符列，"
                    + "平台只做单表直连，需人工拆分或改用视图");
            sourceTable = sourceTableOf(input, warnings);
        } else if (shape.join()) {
            warnings.add("TableInput " + input.name() + " 含 JOIN：平台不能做关联，"
                    + "草稿只含主表 " + (shape.table() == null ? "(未知)" : shape.table()) + " 的 "
                    + shape.columns().size() + " 列"
                    + (shape.droppedJoinColumns() > 0
                            ? "，另有 " + shape.droppedJoinColumns()
                              + " 列来自关联表**无法迁移**（如字典表补充的展示名）；"
                              + "若这些列必须保留，请在源库建视图后再同步"
                            : ""));
        }

        List<ColumnMappingDraft> columns = new ArrayList<>();
        for (FieldMap field : output.fieldMap()) {
            columns.add(new ColumnMappingDraft(field.streamField(), field.sinkColumn()));
        }
        if (!columns.isEmpty() && shape.join() && !shape.columns().isEmpty()) {
            // 写入步骤声明了映射，但原 SQL 是 JOIN：单表同步只能产出主表的列，
            // 因此必须按主表列过滤。不过滤就会生成"列数对得上、运行时报缺字段"的假草稿。
            Set<String> available = new LinkedHashSet<>();
            for (ColumnMappingDraft column : shape.columns()) {
                available.add(column.sinkColumn().toLowerCase(Locale.ROOT));
            }
            List<ColumnMappingDraft> kept = new ArrayList<>();
            int removed = 0;
            for (ColumnMappingDraft column : columns) {
                if (available.contains(column.sinkColumn().toLowerCase(Locale.ROOT))) {
                    kept.add(column);
                } else {
                    removed++;
                }
            }
            if (removed > 0) {
                warnings.add("写入步骤 " + output.name() + " 声明的字段映射里有 " + removed
                        + " 列依赖关联表，已从草稿中移除（单表同步无法产出这些列）");
                columns.clear();
                columns.addAll(kept);
            }
        }
        if (columns.isEmpty()) {
            // 现场两种常见原因都不该让用户"手抄一遍列名"：
            //   1. TableOutput 勾了「不指定字段」（specify_fields=N），列由流决定；
            //   2. 插件式写入步骤只是没写映射。
            // 这时从 TableInput 的 SELECT 列表推导：写库到写库的同步里，两侧列名通常同名，
            // 同名映射是最保守也最有用的推断（仍然是"草稿"，用户可改）。
            List<ColumnMappingDraft> derived = shape.unsupported()
                    ? columnsFromSelect(input)
                    : shape.columns();
            if (!derived.isEmpty()) {
                columns.addAll(derived);
                warnings.add("写入步骤 " + output.name() + " 未声明字段映射，已按 TableInput 的 SELECT 列表"
                        + "推导 " + derived.size() + " 列（同名映射），请核对后使用");
            } else {
                warnings.add("写入步骤 " + output.name() + " 未声明字段映射（Kettle 里是 <field>），"
                        + "且无法从 SELECT 列表推导列；列映射需人工补全");
            }
        }
        if (sourceTable == null) {
            warnings.add("源表名无法确定（SQL 不是简单 SELECT ... FROM 形式），需人工补全");
        }
        // JOIN 场景必须人工确认：丢掉关联列会改变写入的数据内容，不能算"可全自动"
        boolean needsFix = sourceTable == null || sinkTable == null || columns.isEmpty() || shape.join();
        return new TableMappingDraft(sourceTable, sinkTable, List.copyOf(columns), needsFix);
    }

    /**
     * 从 TableInput 的 SELECT 列表推导列映射（同名映射）。
     *
     * <p>只处理"能明确命名"的列：{@code a}、{@code `t`.`a`}、{@code expr AS a}；
     * 遇到 {@code *} 或无法命名的表达式就整体放弃（返回空），由报告要求人工补全——
     * 猜错列名比让人填一遍更糟。
     */
    static List<ColumnMappingDraft> columnsFromSelect(Step input) {
        if (input == null) {
            return List.of();
        }
        String columnsPart = selectColumnsPart(input.sql());
        if (columnsPart == null || columnsPart.contains("*")) {
            return List.of();
        }
        List<ColumnMappingDraft> columns = new ArrayList<>();
        for (String item : splitTopLevel(columnsPart)) {
            String name = columnNameOf(item);
            if (name == null) {
                return List.of();
            }
            columns.add(new ColumnMappingDraft(name, name));
        }
        return columns;
    }

    /** 按顶层逗号切分（括号/引号内的逗号不切）。 */
    static List<String> splitTopLevel(String text) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        char quote = 0;
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quote != 0) {
                current.append(c);
                if (c == quote) {
                    quote = 0;
                }
                continue;
            }
            if (c == '\'' || c == '"' || c == '`') {
                quote = c;
                current.append(c);
            } else if (c == '(') {
                depth++;
                current.append(c);
            } else if (c == ')') {
                depth = Math.max(0, depth - 1);
                current.append(c);
            } else if (c == ',' && depth == 0) {
                parts.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        if (!current.isEmpty()) {
            parts.add(current.toString());
        }
        return parts;
    }

    /**
     * 从一个 SELECT 项里取列名：优先 {@code AS} 别名，否则取最后一个标识符
     * （{@code db.t.col} / {@code `t`.`col`} 都取 col）。认不出就返回 null。
     */
    static String columnNameOf(String item) {
        String text = item.trim();
        if (text.isEmpty()) {
            return null;
        }
        Matcher alias = AS_ALIAS.matcher(text);
        if (alias.find()) {
            String name = stripQuotes(alias.group(1));
            return name.isEmpty() ? null : name;
        }
        Matcher identifiers = IDENTIFIER.matcher(text);
        String last = null;
        while (identifiers.find()) {
            // 三个分支：反引号 / 双引号 / 裸词，取第一个非空分组
            String candidate = identifiers.group(1);
            if (candidate == null) {
                candidate = identifiers.group(2);
            }
            if (candidate == null) {
                candidate = identifiers.group(3);
            }
            if (candidate != null && !candidate.isBlank()
                    && !candidate.chars().allMatch(Character::isDigit)) {
                last = candidate;
            }
        }
        return last;
    }

    private static String stripQuotes(String value) {
        String text = value == null ? "" : value.trim();
        if (text.length() >= 2 && (text.charAt(0) == '`' || text.charAt(0) == '"')) {
            text = text.substring(1, text.length() - 1);
        }
        return text.trim();
    }

    /**
     * SELECT 的解析结果（只覆盖迁移需要的部分）。
     *
     * @param table              主表（FROM 后的第一张表）
     * @param columns            可迁移到单表同步的列
     * @param droppedJoinColumns 因来自关联表而**无法**用单表同步复现的列数
     * @param join               是否含 JOIN
     * @param unsupported        是否是本平台无法处理的形态（子查询/UNION/通配符）
     */
    record SelectShape(String table, List<ColumnMappingDraft> columns,
                       int droppedJoinColumns, boolean join, boolean unsupported) {
        /** 无法处理的形态（子查询/UNION/通配符）。工厂名不能用 unsupported()——会和组件存取方法冲突。 */
        static SelectShape unknown() {
            return new SelectShape(null, List.of(), 0, false, true);
        }
    }

    /**
     * 解析 TableInput 的 SELECT：取主表，并按「能不能用单表同步复现」过滤列。
     *
     * <p>JOIN 的处理是这里最关键的产品判断：现场脚本大量用 {@code LEFT JOIN} 关联字典表
     * 补充展示名（{@code IFNULL(att1.name, m.xxx) AS name}）。平台只做单表直连，
     * **不可能**复现关联结果。所以：
     * <ul>
     *   <li>主表本身是可同步的，取主表的列；</li>
     *   <li>来自关联表的列**直接丢弃并计数**，在报告里明确写出"这 N 列无法迁移"；</li>
     *   <li>结果标记为「需人工确认」——因为丢掉关联列会改变数据内容，用户必须知道。</li>
     * </ul>
     * 早期实现遇到 JOIN 直接整条拒绝（一条映射都不产出），对 30/38 个现场文件等于完全不可用。
     */
    static SelectShape parseSelect(Step input) {
        String sql = normalizeSql(input == null ? null : input.sql());
        if (sql.isBlank()) {
            return SelectShape.unknown();
        }
        String upper = sql.toUpperCase(Locale.ROOT);
        if (upper.contains(" UNION ") || upper.contains("(SELECT") || upper.contains("( SELECT")) {
            return SelectShape.unknown();
        }
        Matcher matcher = SELECT_WITH_FROM.matcher(sql);
        if (!matcher.matches()) {
            return SelectShape.unknown();
        }
        String columnsPart = matcher.group(1).trim();
        String table = lastTablePart(matcher.group(2));
        String maybeAlias = matcher.group(3);
        String rest = matcher.group(4) == null ? "" : matcher.group(4);
        String alias = null;
        if (maybeAlias != null && !maybeAlias.isBlank()) {
            if (CLAUSE_KEYWORDS.contains(maybeAlias.toLowerCase(Locale.ROOT))) {
                // 它是子句关键字（如 WHERE），不是别名：把它放回余下部分
                rest = " " + maybeAlias + rest;
            } else {
                alias = maybeAlias;
            }
        }
        boolean join = rest.toUpperCase(Locale.ROOT).contains(" JOIN ");
        if (columnsPart.contains("*")) {
            // 通配符列：无法枚举，"主表列"也无从判断
            return new SelectShape(table, List.of(), 0, join, true);
        }

        List<ColumnMappingDraft> columns = new ArrayList<>();
        int dropped = 0;
        for (String item : splitTopLevel(columnsPart)) {
            if (item.isBlank()) {
                continue;
            }
            if (dependsOnOtherTable(item, alias)) {
                dropped++;
                continue;
            }
            String name = columnNameOf(item);
            if (name == null) {
                dropped++;
                continue;
            }
            columns.add(new ColumnMappingDraft(name, name));
        }
        return new SelectShape(table, List.copyOf(columns), dropped, join, false);
    }

    /** 该 SELECT 项是否引用了主表之外的别名（即 JOIN 进来的表）。 */
    static boolean dependsOnOtherTable(String item, String drivingAlias) {
        Matcher qualifier = QUALIFIED.matcher(item);
        while (qualifier.find()) {
            String prefix = qualifier.group(1);
            if (CLAUSE_KEYWORDS.contains(prefix.toLowerCase(Locale.ROOT))) {
                continue;
            }
            if (drivingAlias != null && drivingAlias.equalsIgnoreCase(prefix)) {
                continue;
            }
            // 出现「别的别名.列」→ 这一列依赖关联表
            return true;
        }
        return false;
    }

    private static String lastTablePart(String table) {
        Matcher tableMatcher = TABLE_NAME.matcher(table);
        String last = null;
        while (tableMatcher.find()) {
            last = tableMatcher.group(1);
        }
        return last;
    }

    /**
     * 从 TableInput 的 SQL 里取源表与列（**只做文本分析，绝不执行**）。
     *
     * <p>保守策略：只要出现 JOIN / 子查询 / 多表 / 或列是 {@code *}，就判定为「无法自动确定」，
     * 由报告明确要求人工确认，而不是猜一个看起来合理的表名。
     */
    private static String sourceTableOf(Step input, List<String> warnings) {
        String sql = normalizeSql(input.sql());
        if (sql.isBlank()) {
            warnings.add("TableInput " + input.name() + " 没有 SQL，无法确定源表");
            return null;
        }
        String upper = sql.toUpperCase(Locale.ROOT);
        if (upper.contains(" JOIN ") || upper.contains(" UNION ") || upper.contains("(SELECT")) {
            warnings.add("TableInput 的 SQL 含 JOIN/UNION/子查询，平台只做单表迁移，需人工拆分");
            return null;
        }
        Matcher matcher = SIMPLE_SELECT.matcher(sql);
        if (!matcher.matches()) {
            warnings.add("TableInput 的 SQL 不是可识别的简单 SELECT，需人工确认源表与列");
            return null;
        }
        String columnsPart = matcher.group(1).trim();
        if (columnsPart.contains("*")) {
            warnings.add("TableInput 使用通配符列（*），列清单需人工补全");
        }
        String table = matcher.group(2);
        Matcher tableMatcher = TABLE_NAME.matcher(table);
        String last = null;
        while (tableMatcher.find()) {
            last = tableMatcher.group(1);
        }
        return last;
    }

    /**
     * 按跳线把步骤分成互不相连的组（连通分量）。
     *
     * <p>为什么必须按跳线分：Kettle 转换里经常一个文件塞了多条**互不相关**的链路
     * （A→B、C→D）。它们是两条独立的迁移，能安全地拆成两个任务；
     * 而"两读一写"通常是 JOIN/合并，拆开就错了。只看"第一个输入配第一个输出"
     * 两种都会处理错，区别是后者会被静默地迁移成一条错误的单表任务。
     *
     * <p>没有跳线信息时（部分工具导出的 KTR 缺 `<order>`）退化为「整组一起看」：
     * 仍能处理"一读多写"这种确定可拆的形状，但对"多读"只说不能拆，不猜。
     */
    static List<List<Step>> partitionByHops(KettleFile file, List<String> warnings) {
        Map<String, Step> byName = new LinkedHashMap<>();
        for (Step step : file.steps()) {
            byName.putIfAbsent(step.name(), step);
        }

        // 并查集：跳线的两端视为同一组
        Map<String, String> parent = new LinkedHashMap<>();
        for (String name : byName.keySet()) {
            parent.put(name, name);
        }
        boolean anyHop = false;
        for (Hop hop : file.hops()) {
            String from = hop.from();
            String to = hop.to();
            if (!byName.containsKey(from) || !byName.containsKey(to)) {
                // 跳线指向不存在的步骤：文件可能被裁过，不要据此分组
                warnings.add("跳线 " + from + " → " + to + " 指向不存在的步骤，已忽略该跳线");
                continue;
            }
            anyHop = true;
            union(parent, from, to);
        }

        if (!anyHop) {
            // 没有跳线就没有可信的链路边界：**整组一起看**，而不是按步骤各自成组。
            // 各自成组会把"读"和"写"拆到两组，结果一条映射都产不出来——
            // 这是把"信息不足"错当成"链路断开"。
            if (file.steps().size() > 2) {
                warnings.add("该文件没有可用的跳线信息（缺 <order>），无法按链路拆分；"
                        + "只能识别「一读多写」形状，其余请人工确认任务边界");
            }
            return new ArrayList<>(List.of(new ArrayList<>(byName.values())));
        }

        Map<String, List<Step>> groups = new LinkedHashMap<>();
        for (Step step : byName.values()) {
            groups.computeIfAbsent(find(parent, step.name()), key -> new ArrayList<>()).add(step);
        }
        return new ArrayList<>(groups.values());
    }

    private static void union(Map<String, String> parent, String a, String b) {
        String rootA = find(parent, a);
        String rootB = find(parent, b);
        if (!rootA.equals(rootB)) {
            parent.put(rootB, rootA);
        }
    }

    private static String find(Map<String, String> parent, String name) {
        String current = name;
        while (!parent.get(current).equals(current)) {
            String grand = parent.get(parent.get(current));
            parent.put(current, grand);
            current = grand;
        }
        return current;
    }

    /**
     * 一个连通分量内的表映射。
     *
     * <p>三种形状，处理方式不同（这是 B25 的核心判断）：
     * <ul>
     *   <li><b>一读多写</b> → 拆成多条映射。同一源表分别写入不同目标表，
     *       每条各用自己写入步骤的字段映射，不需要猜；</li>
     *   <li><b>多读一写/多读多写</b> → **不产出映射**，只说明不能拆。
     *       这种形状通常是 JOIN/合并，硬拆会把"关联后的结果"错误地描述成"单表直连"；</li>
     *   <li><b>一读一写</b> → 一条映射（常规情况）。</li>
     * </ul>
     */
    private static List<TableMappingDraft> mappingsOf(List<Step> group, List<String> warnings) {
        List<Step> inputs = new ArrayList<>();
        List<Step> writes = new ArrayList<>();
        for (Step step : group) {
            if ("TableInput".equals(step.type())) {
                if (isParameterInput(step)) {
                    // 水位/参数查询：不产出业务列，不能算作"多读汇入"
                    warnings.add("步骤 " + step.name() + " 是取增量的参数查询（如 max(update_time)），"
                            + "不计入数据链路；平台按「全量/增量由任务自己决定」处理");
                    continue;
                }
                inputs.add(step);
            }
            if (isWriteStep(step)) {
                writes.add(step);
            }
        }
        String label = groupLabel(group);

        if (inputs.isEmpty() && writes.isEmpty()) {
            return List.of();
        }
        if (inputs.isEmpty()) {
            warnings.add("链路 " + label + " 只有写入步骤、没有读取步骤，无法推断源表；请人工建任务");
            return List.of();
        }
        if (writes.isEmpty()) {
            warnings.add("链路 " + label + " 只有读取步骤、没有写入步骤，无法推断目标表；请人工补全");
            return List.of();
        }
        if (inputs.size() > 1) {
            warnings.add("链路 " + label + " 有 " + inputs.size()
                    + " 个读取步骤汇入写入，通常是 JOIN/合并；平台只做单表直连，"
                    + "**无法自动拆分**（拆开会把关联结果错写成单表迁移），请人工拆成多个任务");
            return List.of();
        }

        List<TableMappingDraft> mappings = new ArrayList<>();
        Step input = inputs.get(0);
        if (writes.size() > 1) {
            warnings.add("链路 " + label + " 是「一读多写」：已按目标表拆成 " + writes.size()
                    + " 条表映射（同一源表分别写入不同目标表）");
        }
        for (Step write : writes) {
            TableMappingDraft mapping = buildMapping(input, write, warnings);
            if (mapping != null) {
                mappings.add(mapping);
            }
        }
        return mappings;
    }

    private static boolean isWriteStep(Step step) {
        String type = step.type() == null ? "" : step.type();
        return "TableOutput".equals(type)
                || "InsertUpdate".equals(type)
                || "DorisStreamLoaderStep".equals(type)
                || "DorisSink".equals(type)
                || "DorisStreamLoad".equals(type);
    }

    /**
     * 是否是「参数型输入」：SQL 形如 {@code SELECT MAX(ts) FROM t}，
     * 只用于给下一步取增量水位，不产出任何业务列。
     *
     * <p>为什么必须区分：现场转换里常见「一个取 max(update_time) + 一个取全量数据」两个
     * TableInput 汇入同一个写入步骤。早期实现把它们都算成"多读汇入"，直接判定为 JOIN 而
     * **一条映射都不产出**——文件看起来完全不可迁移，实际上只是多了一个水位查询。
     */
    static boolean isParameterInput(Step step) {
        if (!"TableInput".equals(step.type())) {
            return false;
        }
        String sql = normalizeSql(step.sql());
        if (sql.isBlank()) {
            return false;
        }
        // 形如 `select '2026-09-01 00:00:00' as start_date`：**整条 SQL 没有 FROM**，
        // 只产出一个常量给下一步当参数（现场 backfill 转换大量这样写）。
        // 它不是数据链路，不能算作"多读汇入"。
        if (!HAS_FROM.matcher(sql).find()) {
            return true;
        }
        SelectShape shape = parseSelect(step);
        if (shape.table() == null || shape.unsupported()) {
            // 有 FROM 但解析不出主表（JOIN/子查询/通配符）→ 是数据输入，交给下游判定。
            // 这里必须排除通配符：`SELECT * FROM t` 的投影是 *，不满足"全是表达式"，
            // 会被误判成水位查询（曾经真的误判，导致通配符文件连"需人工补列"的提示都没有）。
            return false;
        }
        if (shape.join()) {
            return false;
        }
        String columns = selectColumnsPart(sql);
        if (columns == null) {
            return false;
        }
        // 核心判据：**所有投影都是表达式**（函数/常量），没有一个是裸列名。
        //   * `SELECT MAX(update_time) AS last_ts`                → 水位
        //   * `SELECT COALESCE(DATE_SUB(MAX(t),...)) AS a, NOW() AS b` → 时间窗口
        //   * `SELECT id, name FROM t`                            → 数据（有裸列名）
        // 现场三类脚本都靠这条规则区分开；用"聚合 + 无顶层逗号"判会把时间窗口那个漏掉。
        for (String item : splitTopLevel(columns)) {
            if (isPlainColumn(item)) {
                return false;
            }
        }
        return true;
    }

    /** 该 SELECT 项去掉 AS 别名后是否只是一个裸列名（`col` / `t.col` / `` `t`.`col` ``）。 */
    static boolean isPlainColumn(String item) {
        String text = item.trim();
        if (text.isEmpty()) {
            return false;
        }
        Matcher alias = AS_ALIAS.matcher(text);
        if (alias.find()) {
            // 有 AS 别名：看表达式部分是不是裸列（`m.name AS n` 仍是列）
            text = text.substring(0, alias.start()).trim();
        }
        if (text.isEmpty()) {
            return false;
        }
        return PLAIN_COLUMN.matcher(text).matches();
    }

    /** SELECT 列表里是否在**顶层**出现逗号（括号内的逗号不算）。 */
    static boolean hasTopLevelComma(String text) {
        int depth = 0;
        char quote = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                }
                continue;
            }
            if (c == '\'' || c == '"' || c == '`') {
                quote = c;
            } else if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth = Math.max(0, depth - 1);
            } else if (c == ',' && depth == 0) {
                return true;
            }
        }
        return false;
    }

    /** 取 SELECT 列表的原文（不含 FROM 之后）。 */
    private static String selectColumnsPart(String sql) {
        Matcher matcher = SIMPLE_SELECT.matcher(normalizeSql(sql));
        return matcher.matches() ? matcher.group(1).trim() : null;
    }

    /**
     * 规范化 SQL 文本：去首尾空白与**结尾分号**。
     *
     * <p>现场脚本几乎都写成 {@code SELECT ... FROM t;}（带分号），
     * 早期实现直接对原文做 {@code $} 匹配，分号一出现整条 SQL 就"不可识别"，
     * 于是所有文件都被判成需要人工确认——这是本轮最主要的误判来源。
     */
    static String normalizeSql(String sql) {
        String text = sql == null ? "" : sql.trim();
        while (text.endsWith(";")) {
            text = text.substring(0, text.length() - 1).trim();
        }
        return text;
    }

    private static String groupLabel(List<Step> group) {
        List<String> names = group.stream().map(Step::name).toList();
        return names.size() <= 3 ? String.join("→", names)
                : String.join(", ", names.subList(0, 3)) + " 等 " + names.size() + " 步";
    }

    private static TaskSpecDraft buildDraft(KettleFile file, List<TableMappingDraft> tables) {
        Connection sourceConnection = findConnection(file,
                tables.isEmpty() ? null : sourceConnectionName(file, tables.get(0)));

        List<String> notes = new ArrayList<>();
        if (sourceConnection != null) {
            notes.add("源连接来自 Kettle：" + describe(sourceConnection)
                    + "（请在平台新建/选择对应数据源）");
        } else {
            notes.add("未能确定源连接，请在草稿里选择数据源");
        }
        notes.add("目标端按 Doris 处理；表名与列名沿用 Kettle 中的写法，请按 Doris 规范核对（大小写/关键字）");
        if (tables.size() > 1) {
            notes.add("草稿包含 " + tables.size() + " 条表映射；平台一个任务一张表，请分别建任务"
                    + "（同一份任务无法同时写多张表）");
        }
        notes.add("草稿仅包含单表直连链路；脚本、外部命令、复杂 SQL 未被迁移");

        return new TaskSpecDraft(
                sourceConnection == null ? null : sourceConnection.host(),
                sourceConnection == null ? null : sourceConnection.database(),
                file.name(),
                1,
                tables,
                List.copyOf(notes));
    }

    /**
     * 源连接取业务数据输入（而非水位/参数查询）的连接。
     *
     * <p>现场不少转换把 {@code last_ts} 水位查询排在业务 TableInput 前面；若简单取第一个
     * TableInput，会把水位所在的 Doris 目标库误当成源库，草稿的
     * {@code sourceHostHint}/{@code sourceDatabaseHint} 便指向目标库，一键建任务时源数据源
     * 匹配失败、源表名也会丢掉库名前缀。这里优先按映射的源表匹配业务输入，匹配不到时
     * 退回第一个非参数 TableInput。
     */
    private static String sourceConnectionName(KettleFile file, TableMappingDraft mapping) {
        String fallback = null;
        for (Step step : file.steps()) {
            if (!"TableInput".equals(step.type()) || isParameterInput(step)) {
                continue;
            }
            if (fallback == null) {
                fallback = step.connection();
            }
            if (mapping != null && mapping.sourceTable() != null) {
                SelectShape shape = parseSelect(step);
                if (!shape.unsupported() && !shape.join()
                        && mapping.sourceTable().equalsIgnoreCase(shape.table())
                        && step.connection() != null && !step.connection().isBlank()) {
                    return step.connection();
                }
            }
        }
        return fallback;
    }

    private static Connection findConnection(KettleFile file, String name) {
        if (name == null || name.isBlank()) {
            return file.connections().isEmpty() ? null : file.connections().get(0);
        }
        for (Connection connection : file.connections()) {
            if (name.equals(connection.name())) {
                return connection;
            }
        }
        return null;
    }

    private static String describe(Connection connection) {
        StringBuilder text = new StringBuilder(connection.name());
        if (connection.type() != null && !connection.type().isBlank()) {
            text.append("（").append(connection.type()).append("）");
        }
        if (connection.host() != null && !connection.host().isBlank()) {
            text.append(" ").append(connection.host());
            if (connection.port() != null && !connection.port().isBlank()) {
                text.append(":").append(connection.port());
            }
        }
        if (connection.database() != null && !connection.database().isBlank()) {
            text.append("/").append(connection.database());
        }
        return text.toString();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    /** 未使用但保留：去重用的稳定集合（后续做多转换合并时会用到）。 */
    private static Set<String> distinct(List<String> values) {
        return new LinkedHashSet<>(values);
    }
}
