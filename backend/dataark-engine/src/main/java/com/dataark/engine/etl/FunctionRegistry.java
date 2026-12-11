package com.dataark.engine.etl;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 函数白名单 V1（见 docs/ETL-FUNCTION-WHITELIST.md）。
 *
 * <p>**这不是"CDC 支持什么"的清单**，而是"同一份 AST 渲染到 CDC 与 MySQL 后语义一致、
 * 且被真实引擎验证过"的清单。白名单之外的函数一律拒绝（{@code E101}）。
 *
 * <p>V1 只开三个函数式能力：{@code CAST}（语法节点）、{@code ROUND}、{@code UPPER}，
 * 加上列直通/列改名/同型算术。每条都有 P0 实测证据；其余函数等 P1 的语义矩阵跑完再逐批升级。
 */
public final class FunctionRegistry {

    /** 函数参数的类型类别，用于校验与返回类型推断。 */
    public enum ArgKind {
        /** 数值（INT/BIGINT/DECIMAL）。 */
        NUMERIC,
        /** 字符串。 */
        STRING,
        /** 非负整数字面量（ROUND 的小数位数）。 */
        NON_NEGATIVE_INTEGER_LITERAL
    }

    /**
     * 一个白名单函数的签名。
     *
     * @param name  规范名（渲染时两侧一致，CDC 的 Calcite 与 MySQL 都认大写函数名）
     * @param kinds 参数类别，顺序即位置
     */
    public record FunctionSpec(String name, List<ArgKind> kinds) {

        public int arity() {
            return kinds.size();
        }
    }

    private static final Map<String, FunctionSpec> SPECS = Map.of(
            "ROUND", new FunctionSpec("ROUND", List.of(ArgKind.NUMERIC, ArgKind.NON_NEGATIVE_INTEGER_LITERAL)),
            "UPPER", new FunctionSpec("UPPER", List.of(ArgKind.STRING)));

    private FunctionRegistry() {
    }

    /** 按名查找（大小写不敏感；返回规范 spec）。 */
    public static Optional<FunctionSpec> find(String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(SPECS.get(name.toUpperCase(Locale.ROOT)));
    }

    /** 白名单里的全部函数名（用于错误文案与文档一致性测试）。 */
    public static List<String> allowedNames() {
        return SPECS.values().stream().map(FunctionSpec::name).sorted().toList();
    }
}
