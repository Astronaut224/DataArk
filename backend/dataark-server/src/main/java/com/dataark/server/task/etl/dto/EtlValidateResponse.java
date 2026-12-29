package com.dataark.server.task.etl.dto;

import com.dataark.server.task.etl.EtlConfigValidator;
import java.util.List;

/**
 * 试算/校验结果。
 *
 * <p>三个**必须区分**的结论层级（你的要求，也是 P0 的教训）：
 * <ol>
 *   <li>{@code staticCheck}：类型/白名单/禁止项（毫秒级，不连引擎）；</li>
 *   <li>{@code compileCheck}：L4 用 Flink CDC 自己的编译器校验（离线，不提交作业）；</li>
 *   <li>{@code trial}：**真实数据**跑一遍只读样本（可选，连源库）。</li>
 * </ol>
 * 三者任一未通过都不得视为"可用"；L4 不可用时状态是 {@code L4_UNAVAILABLE}，
 * <b>不等于</b>通过（界面必须显示"未验证"）。
 *
 * @param status     PASSED / FAILED / L4_UNAVAILABLE / UNVERIFIED
 * @param problems   结构化问题（带阶段、字段与建议）
 * @param columns    计算列的双渲染结果与推断类型
 * @param filter    过滤条件的双渲染结果
 * @param l4        L4 结论
 * @param trial     样本试算结果（未请求时为 {@code null}）
 */
public record EtlValidateResponse(
        String status,
        List<Stage> stages,
        List<EtlConfigValidator.Problem> problems,
        List<ColumnPreview> columns,
        FilterPreview filter,
        L4View l4,
        TrialView trial,
        SqlView sql) {

    /** 阶段执行情况：让界面能显示"哪些检查做了、哪些没做"。 */
    public record Stage(String name, boolean executed, boolean passed, String detail) {

        public static final String STATIC = "static";
        public static final String COMPILE = "compile";
        public static final String TRIAL = "trial";
    }

    /** 计算列预览。 */
    public record ColumnPreview(String sinkColumn, String cdcText, String mysqlText, String type,
                                boolean nullable) {
    }

    /** 过滤条件预览。 */
    public record FilterPreview(String cdcText, String mysqlText) {
    }

    /** SQL 模式派生结果：规范化 SQL + 全部输出列（映射与计算列）。 */
    public record SqlView(String normalizedSql, List<SqlOutput> outputs, FilterPreview filter) {
    }

    /** SQL 模式下的一列输出。 */
    public record SqlOutput(String sinkColumn, String sourceColumn, String cdcText,
                            String mysqlText, String type, boolean nullable, boolean computed) {
    }

    /** L4 结论。 */
    public record L4View(boolean available, boolean compiled, String detail) {
    }

    /**
     * 样本试算结果。
     *
     * @param sourceColumns 参与计算的源列（**只回显被引用的列**，不是整行）
     * @param rows          每行：源值 → 计算结果 → 是否通过过滤
     * @param truncated     是否被行数上限截断（必须如实标注）
     * @param warnings      非致命提示
     */
    public record TrialView(List<String> sourceColumns,
                            List<String> computedColumns,
                            List<TrialRow> rows,
                            boolean truncated,
                            List<String> warnings) {
    }

    /** 一行样本：源值、计算值、过滤判定。 */
    public record TrialRow(java.util.Map<String, Object> source,
                           java.util.Map<String, Object> computed,
                           Boolean filterPassed) {
    }
}
