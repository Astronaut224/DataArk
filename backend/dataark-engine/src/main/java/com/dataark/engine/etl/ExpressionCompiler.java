package com.dataark.engine.etl;

import com.dataark.engine.etl.TypeIssue.Issues;
import java.util.ArrayList;
import java.util.List;

/**
 * 表达式编译门面：**解析 → 类型校验 → 双渲染 → L4**，一次调用给出全部结论。
 *
 * <p>这是 P2 接 YAML 生成、P3 接补数 SQL、P4 接核对期望值时**唯一**应该调用的入口；
 * 三处各自去调 {@link TypeChecker} 或渲染器会重新制造口径分裂。
 *
 * <p>结果里同时保留 CDC 文本与 MySQL 文本，并强制它们来自**同一个** AST——
 * 这是"三路口径一致"的构造性保证（ADR-0061 决策 2）。
 */
public final class ExpressionCompiler {

    private ExpressionCompiler() {
    }

    /**
     * 编译结果。
     *
     * @param cdcText   可直接放进 {@code transform.projection} 的表达式文本
     * @param mysqlText 可用于补数 SELECT / 核对期望值的 MySQL 文本
     * @param type      表达式的推断类型
     * @param nullable  结果是否可能为 NULL
     * @param issues    全部问题（为空表示通过 L1–L3）
     * @param l4        L4 结论（可能"不可用"）
     */
    public record CompileResult(String cdcText, String mysqlText, SqlType type, boolean nullable,
                                List<TypeIssue> issues, L4Result l4) {

        public boolean ok() {
            return issues.isEmpty() && type != null;
        }

        /** L4 通过（注意：不可用不算通过）。 */
        public boolean l4Verified() {
            return l4 != null && l4.verifiedOk();
        }

        public List<String> codes() {
            return issues.stream().map(TypeIssue::code).toList();
        }
    }

    /** 只做 L1–L3（不跑 L4），用于不需要真实编译校验的场合（例如前端即时提示）。 */
    public static CompileResult compileStatic(String text, List<EtlColumn> sourceColumns,
                                              ValidationOptions options) {
        return compile(text, sourceColumns, options, null);
    }

    /**
     * 完整编译（**从 AST 直接开始**：持久化配置的唯一路径）。
     *
     * <p>与 {@link #compile(String, List, ValidationOptions, L4Validator)} 的区别只是"不经过文本解析"。
     * P2 起配置以 AST JSON 落库，恢复时必须走这条重载——重新解析文本会引入
     * "当时校验通过、后来语法变了"的不确定性（ETL-P2-DESIGN §1.2）。
     */
    public static CompileResult compileExpression(Expression ast, List<EtlColumn> sourceColumns,
                                                  ValidationOptions options, L4Validator l4Validator) {
        List<TypeIssue> issues = new ArrayList<>();
        TypeChecker checker = new TypeChecker(sourceColumns,
                options == null ? ValidationOptions.strict() : options);
        TypeChecker.Result checked = checker.check(ast);
        if (!checked.ok()) {
            return new CompileResult(null, null, null, true, checked.issues(), null);
        }
        return finishCompile(checked.typed(), sourceColumns, l4Validator, issues);
    }

    /**
     * 完整编译。
     *
     * @param text          受限表达式文本（界面将来由构建器生成同一个 AST，不必经过文本）
     * @param sourceColumns 源表列（含可空性——可空性直接决定能否通过算术/比较校验）
     * @param options       风险确认开关，默认 {@link ValidationOptions#strict()}
     * @param l4Validator   L4 校验器；{@code null} 表示本次不校验（结果里 {@code l4} 为 null）
     */
    public static CompileResult compile(String text, List<EtlColumn> sourceColumns,
                                        ValidationOptions options, L4Validator l4Validator) {
        List<TypeIssue> issues = new ArrayList<>();
        Expression ast;
        try {
            ast = RestrictedExpressionParser.parse(text);
        } catch (RestrictedExpressionParser.SyntaxException e) {
            issues.add(new TypeIssue(Issues.SYNTAX, e.getMessage()));
            return new CompileResult(null, null, null, true, List.copyOf(issues), null);
        }

        TypeChecker checker = new TypeChecker(sourceColumns,
                options == null ? ValidationOptions.strict() : options);
        TypeChecker.Result checked = checker.check(ast);
        if (!checked.ok()) {
            return new CompileResult(null, null, null, true, checked.issues(), null);
        }
        return finishCompile(checked.typed(), sourceColumns, l4Validator, issues);
    }

    /** 双渲染 + L4：两条编译入口共用，保证行为完全一致。 */
    private static CompileResult finishCompile(TypeChecker.Typed typed, List<EtlColumn> sourceColumns,
                                               L4Validator l4Validator, List<TypeIssue> issues) {
        String cdcText = CdcRenderer.render(typed.expression());
        String mysqlText = MysqlRenderer.render(typed.expression());

        L4Result l4 = null;
        if (l4Validator != null) {
            // L4 只看 CDC 侧：MySQL 侧的可执行性由 L3（源库试算）负责，两者互不替代
            List<L4Validator.ProjectionItem> items = List.of(
                    new L4Validator.ProjectionItem(cdcText, outputName(), typed.type()));
            l4 = l4Validator.validateProjection(items, sourceColumns);
            if (l4.available() && !l4.compiled()) {
                issues.add(new TypeIssue(Issues.L4_COMPILE_FAILED,
                        "Flink CDC 编译校验未通过：" + l4.detail()));
            }
            if (!l4.available()) {
                issues.add(new TypeIssue(Issues.L4_UNAVAILABLE,
                        "未能执行 Flink CDC 编译校验（" + l4.detail() + "）；"
                                + "该表达式**没有**被真实引擎验证过，不能视为可执行"));
            }
        }
        return new CompileResult(cdcText, mysqlText, typed.type(), typed.nullable(),
                List.copyOf(issues), l4);
    }

    /** L4 投影项需要一个列名，表达式本身没有列名，统一用占位名。 */
    private static String outputName() {
        return "c_etl_expr";
    }
}
