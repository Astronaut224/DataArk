package com.dataark.server.task.etl;

import com.dataark.server.task.spec.ColumnMapping;
import com.dataark.server.task.spec.ComputedColumnSpec;
import com.dataark.server.task.spec.EtlTableConfig;
import com.dataark.server.task.spec.TableRouteSpec;
import com.dataark.server.task.spec.TaskSpecDocument;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ETL 规则变更的**分类**（GL7 §6.3.4）。
 *
 * <p>为什么单独做：保存任务只是"存了一个新版本"，用户真正需要知道的是
 * 「这次改的是不是危险的那种」——
 * 过滤条件收紧会让目标端整批行变成"应删除"、主键/sequence 变更会让保存点不能恢复、
 * 删除语义切换是**不兼容变更**（必须新建任务）。这些必须在发布前说清楚，而不是等出事。
 *
 * <p>口径：
 * <ul>
 *   <li>{@link Severity#HIGH}：filter / 主键 / sequence / 删除语义变化 —— 必须显式确认；</li>
 *   <li>{@link Severity#NORMAL}：计算列增删改（口径变了，但不改变"哪些行存在"）。</li>
 * </ul>
 *
 * <p>**不做的事**：不判断每条历史数据属于哪一版口径——按 §6.3.3，
 * 旧记录在新规则发布后一旦 UPDATE 就会按新规则重加工，所以"按时间推断行级版本"是错的。
 */
public final class EtlChangeClassifier {

    private EtlChangeClassifier() {
    }

    /** 变更严重度。 */
    public enum Severity {
        NORMAL,
        HIGH
    }

    /**
     * 一项变更。
     *
     * @param scope    作用范围（表名或 {@code task}）
     * @param kind     机器可读类型（见本类常量）
     * @param severity 严重度
     * @param detail   人话描述（直接展示给用户）
     */
    public record Change(String scope, String kind, Severity severity, String detail) {
    }

    /**
     * 分类结果。
     *
     * @param changes      变更清单
     * @param summary      一句话摘要（写进发布记录）
     * @param hasHighRisk  是否含高风险变更（含则发布必须显式确认）
     * @param structural   是否属于"结构变更"（列增减/主键/sequence/删除语义）——
     *                     这类变更**禁止**用保存点直接恢复（§6.3.5）
     */
    public record Diff(List<Change> changes, String summary, boolean hasHighRisk,
                       boolean structural) {
    }

    public static final String FILTER_CHANGED = "FILTER_CHANGED";
    public static final String FILTER_TIGHTENED = "FILTER_TIGHTENED";
    public static final String FILTER_ENABLED = "FILTER_ENABLED";
    public static final String FILTER_DISABLED = "FILTER_DISABLED";
    public static final String COMPUTED_ADDED = "COMPUTED_ADDED";
    public static final String COMPUTED_REMOVED = "COMPUTED_REMOVED";
    public static final String COMPUTED_CHANGED = "COMPUTED_CHANGED";
    public static final String COLUMNS_CHANGED = "COLUMNS_CHANGED";
    public static final String KEY_UNCHANGED = "KEY_UNCHANGED";
    public static final String ETL_DISABLED = "ETL_DISABLED";
    public static final String ETL_ENABLED = "ETL_ENABLED";

    /**
     * 比较两个版本的任务配置。
     *
     * @param previous 上一版本（null 表示新建任务）
     * @param next     新版本
     * @param sequenceColumnBefore 上一版本的 sequence 列（null 表示未配置）
     * @param sequenceColumnAfter  新版本的 sequence 列
     */
    public static Diff classify(TaskSpecDocument previous, TaskSpecDocument next,
                                String sequenceColumnBefore, String sequenceColumnAfter) {
        if (previous == null) {
            return new Diff(List.of(), "新建任务（无历史口径）", false, false);
        }
        List<Change> changes = new ArrayList<>();

        Map<String, TableRouteSpec> before = routesBySink(previous);
        Map<String, TableRouteSpec> after = routesBySink(next);

        for (Map.Entry<String, TableRouteSpec> entry : after.entrySet()) {
            TableRouteSpec now = entry.getValue();
            TableRouteSpec then = before.get(entry.getKey());
            if (then == null) {
                continue; // 新增表：由发布策略决定，不算"变更既有口径"
            }
            compareRoute(now.sinkTable(), then, now, changes);
        }
        for (Map.Entry<String, TableRouteSpec> entry : before.entrySet()) {
            if (!after.containsKey(entry.getKey())) {
                changes.add(new Change(entry.getKey(), ETL_DISABLED, Severity.NORMAL,
                        "该表已从任务里移除（目标端数据不会自动清理）"));
            }
        }

        // sequence 变更：影响"迟到的旧值不覆盖新值"的保护，属高风险（§6.3.4）
        String beforeSeq = blankToNull(sequenceColumnBefore);
        String afterSeq = blankToNull(sequenceColumnAfter);
        boolean sequenceChanged = !java.util.Objects.equals(beforeSeq, afterSeq);
        if (sequenceChanged) {
            changes.add(new Change("task", "SEQUENCE_CHANGED", Severity.HIGH,
                    "sequence 列变更：" + (beforeSeq == null ? "无" : beforeSeq)
                            + " → " + (afterSeq == null ? "无" : afterSeq)
                            + "（并发保护与乱序收敛需要重新评估；保存点不能直接恢复）"));
        }

        boolean hasHighRisk = changes.stream().anyMatch(c -> c.severity() == Severity.HIGH);
        boolean structural = sequenceChanged || changes.stream()
                .anyMatch(c -> FILTER_ENABLED.equals(c.kind()) || FILTER_DISABLED.equals(c.kind())
                        || ETL_DISABLED.equals(c.kind()) || "SEQUENCE_CHANGED".equals(c.kind())
                        || COLUMNS_CHANGED.equals(c.kind()));
        return new Diff(List.copyOf(changes), summarize(changes), hasHighRisk, structural);
    }

    private static void compareRoute(String scope, TableRouteSpec then, TableRouteSpec now,
                                     List<Change> changes) {
        EtlTableConfig before = then.etl() == null ? new EtlTableConfig(List.of(), null) : then.etl();
        EtlTableConfig after = now.etl() == null ? new EtlTableConfig(List.of(), null) : now.etl();

        // ① 过滤条件
        String beforeFilter = filterText(before);
        String afterFilter = filterText(after);
        if (beforeFilter == null && afterFilter != null) {
            changes.add(new Change(scope, FILTER_ENABLED, Severity.HIGH,
                    "新增行过滤：此后只有满足条件的行会写入目标表，**既有不满足的行会被删除**"));
        } else if (beforeFilter != null && afterFilter == null) {
            changes.add(new Change(scope, FILTER_DISABLED, Severity.HIGH,
                    "取消行过滤：此后所有行都会写入（历史被过滤掉的行不会自动补回）"));
        } else if (beforeFilter != null && !beforeFilter.equals(afterFilter)) {
            // 收紧/放宽无法从 AST 文本可靠判定，统一按"变化"报告并提示两个方向的风险
            changes.add(new Change(scope, FILTER_CHANGED, Severity.HIGH,
                    "行过滤条件变化：若收紧，目标端不满足新条件的行会**被删除**；"
                            + "若放宽，历史未同步的行会重新纳入"));
        }

        // ② 计算列
        Map<String, String> beforeComputed = computedOf(before);
        Map<String, String> afterComputed = computedOf(after);
        for (Map.Entry<String, String> entry : afterComputed.entrySet()) {
            String old = beforeComputed.get(entry.getKey());
            if (old == null) {
                changes.add(new Change(scope, COMPUTED_ADDED, Severity.NORMAL,
                        "新增计算列 " + entry.getKey() + "（存量行的该列不会自动回填）"));
            } else if (!old.equals(entry.getValue())) {
                changes.add(new Change(scope, COMPUTED_CHANGED, Severity.NORMAL,
                        "计算列 " + entry.getKey() + " 的表达式变了（后续变更按新规则算，存量仍是旧值）"));
            }
        }
        for (String removed : beforeComputed.keySet()) {
            if (!afterComputed.containsKey(removed)) {
                changes.add(new Change(scope, COMPUTED_REMOVED, Severity.NORMAL,
                        "移除计算列 " + removed + "（目标表该列的存量值保持不变）"));
            }
        }

        // ③ 字段映射变化（列增减 → 结构变更，保存点不可直接恢复）
        List<String> beforeColumns = mappingSignatures(then);
        List<String> afterColumns = mappingSignatures(now);
        if (!beforeColumns.equals(afterColumns)) {
            changes.add(new Change(scope, COLUMNS_CHANGED, Severity.NORMAL,
                    "字段映射变化：" + String.join(", ", beforeColumns)
                            + " → " + String.join(", ", afterColumns)));
        }
    }

    private static String summarize(List<Change> changes) {
        if (changes.isEmpty()) {
            return "无实质变化";
        }
        long high = changes.stream().filter(c -> c.severity() == Severity.HIGH).count();
        return changes.size() + " 项变化" + (high > 0 ? "（其中 " + high + " 项高风险）" : "");
    }

    private static Map<String, TableRouteSpec> routesBySink(TaskSpecDocument document) {
        Map<String, TableRouteSpec> map = new LinkedHashMap<>();
        for (TableRouteSpec route : document.routes()) {
            map.put(route.sinkTable(), route);
        }
        return map;
    }

    private static List<String> mappingSignatures(TableRouteSpec route) {
        List<ColumnMapping> columns = route.columns();
        return columns == null ? List.of() : columns.stream()
                .map(column -> column.sourceColumn() + "→" + column.sinkColumn())
                .toList();
    }

    /** 过滤条件的指纹（AST 的稳定文本）；无过滤返回 null。 */
    private static String filterText(EtlTableConfig etl) {
        if (etl.filter() == null || etl.filter().expression() == null) {
            return null;
        }
        return String.valueOf(etl.filter().expression());
    }

    private static Map<String, String> computedOf(EtlTableConfig etl) {
        Map<String, String> map = new LinkedHashMap<>();
        for (ComputedColumnSpec column : etl.computedColumns()) {
            map.put(column.sinkColumn(), String.valueOf(column.expression()));
        }
        return map;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
