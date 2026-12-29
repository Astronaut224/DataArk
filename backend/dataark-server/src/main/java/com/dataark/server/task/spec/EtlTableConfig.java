package com.dataark.server.task.spec;

import java.util.List;

/**
 * 单表的 ETL 配置（持久化在 {@code spec_json} 的 {@code routes[].etl}）。
 *
 * <p>三个约束（ETL-P2-DESIGN §1、§6）：
 * <ol>
 *   <li>{@code expression} 是 **AST JSON**，执行配置的唯一真实来源；
 *       {@code expressionText} 只是保存时反渲染生成的**只读预览**，前端提交它也不会被采信；</li>
 *   <li>缺失（{@code null}）= 该表不做 ETL，旧任务天然是"未启用"；</li>
 *   <li>{@code expressionAstVersion} 与 {@code etlRulesVersion} 分别是**单条表达式结构版本**与
 *       **整个 ETL 规则格式版本**，用于将来升级时判定能否解释历史配置。</li>
 * </ol>
 *
 * @param computedColumns       计算列（顺序即 projection 顺序）
 * @param filter                行过滤；{@code null} 表示不过滤
 * @param expressionAstVersion  单条表达式的 AST 结构版本，默认 {@link #CURRENT_EXPRESSION_AST_VERSION}
 */
public record EtlTableConfig(
        List<ComputedColumnSpec> computedColumns,
        FilterSpec filter,
        int expressionAstVersion,
        String inputMode,
        String sqlText) {

    /** 与引擎 {@code ExpressionJson.CURRENT_AST_VERSION} 保持一致（引擎侧有测试锁定两者相等）。 */
    public static final int CURRENT_EXPRESSION_AST_VERSION = 1;
    /** 结构化构建器（默认，旧任务/旧请求缺省即此模式）。 */
    public static final String MODE_BUILDER = "BUILDER";
    /** 受限 SQL 表输入（批次 S；只作为输入前端，执行仍读派生 AST）。 */
    public static final String MODE_SQL = "SQL";

    public EtlTableConfig {
        computedColumns = computedColumns == null ? List.of() : List.copyOf(computedColumns);
        if (expressionAstVersion <= 0) {
            expressionAstVersion = CURRENT_EXPRESSION_AST_VERSION;
        }
        inputMode = inputMode == null || inputMode.isBlank()
                ? MODE_BUILDER : inputMode.trim().toUpperCase(java.util.Locale.ROOT);
        if (!MODE_BUILDER.equals(inputMode) && !MODE_SQL.equals(inputMode)) {
            inputMode = MODE_BUILDER;
        }
        sqlText = MODE_SQL.equals(inputMode) && sqlText != null && !sqlText.isBlank()
                ? sqlText : null;
    }

    /** 兼容构造：默认 AST 版本。 */
    public EtlTableConfig(List<ComputedColumnSpec> computedColumns, FilterSpec filter) {
        this(computedColumns, filter, CURRENT_EXPRESSION_AST_VERSION, MODE_BUILDER, null);
    }

    /** 兼容构造：构建器模式 + 默认 AST 版本（既有调用点）。 */
    public EtlTableConfig(List<ComputedColumnSpec> computedColumns, FilterSpec filter, int expressionAstVersion) {
        this(computedColumns, filter, expressionAstVersion, MODE_BUILDER, null);
    }

    public boolean isEmpty() {
        // SQL 模式即使只有直通映射（没有计算列/过滤）也属于 ETL 输入，必须经过闸门与校验
        return !sqlMode() && computedColumns.isEmpty() && filter == null;
    }

    public boolean sqlMode() {
        return MODE_SQL.equals(inputMode);
    }

    /** 目标列名列表（字段映射与计算列共享命名空间，重复会在保存期被拒）。 */
    public List<String> sinkColumnNames() {
        return computedColumns.stream().map(ComputedColumnSpec::sinkColumn).toList();
    }
}
