package com.dataark.engine.pipeline;

import com.dataark.engine.spec.ColumnProjection;
import com.dataark.engine.spec.ComputedColumn;
import com.dataark.engine.spec.TableTransform;
import java.util.List;

/**
 * 专门的 transform 渲染器：把内部 {@link TableTransform} 映射成 **Flink CDC 3.7 认得的两样东西**——
 * {@code transform[].projection} 与 {@code transform[].filter}。
 *
 * <p>为什么单独一层（而不是直接写在 YAML 生成器里）：
 * <ul>
 *   <li>P2 引入了计算列，{@code projection} 的拼装规则不再等于"列名 + AS"，需要集中一处；</li>
 *   <li>**只允许输出 CDC 原生属性**——本类不产生任何自定义 YAML 键，
 *       将来若要加属性必须同时改这里与真机验证清单，避免"想着方便就塞个自定义键"；</li>
 *   <li>补数（P3）与核对（P4）要复用同一份规则，不能各拼一套。</li>
 * </ul>
 *
 * <p>语法边界：计算列的表达式文本由 P1 的 {@code CdcRenderer} 产出，本类只做拼接与转义，
 * **不做任何"修正"**；拼接后仍必须过 L4（真机编译校验），见 ETL-P2-DESIGN §5.5。
 */
public final class TransformRenderer {

    private TransformRenderer() {
    }

    /**
     * 渲染 {@code projection}：列映射（可改名）在前，计算列（{@code 表达式 AS 列}）在后。
     *
     * <p>没有任何列映射也没有计算列时返回空串——调用方应据此省略整条 transform。
     */
    public static String projection(TableTransform transform) {
        StringBuilder out = new StringBuilder(128);
        for (ColumnProjection column : transform.columns()) {
            if (!out.isEmpty()) {
                out.append(", ");
            }
            out.append(column.sourceColumn());
            if (column.renamed()) {
                out.append(" AS ").append(column.sinkColumn());
            }
        }
        for (ComputedColumn column : transform.computedColumns()) {
            if (!out.isEmpty()) {
                out.append(", ");
            }
            out.append(column.cdcExpression()).append(" AS ").append(column.sinkColumn());
        }
        return out.toString();
    }

    /**
     * 渲染 {@code filter}（CDC 文本），没有过滤时返回 {@code null}。
     *
     * <p>父子表达式已由 {@code CdcRenderer} 加上括号，这里不再二次包裹，
     * 避免出现 {@code ((a > 0))} 这类无意义差异（会影响 YAML 审计比对）。
     */
    public static String filter(TableTransform transform) {
        String filter = transform.filter();
        return filter == null || filter.isBlank() ? null : filter;
    }

    /** 该 transform 是否会产生任何输出（否则应整体省略）。 */
    public static boolean isEmpty(TableTransform transform) {
        return projection(transform).isEmpty() && filter(transform) == null;
    }

    /** 供 YAML 生成器使用：需要输出 transform 的表。 */
    public static List<TableTransform> effective(List<TableTransform> transforms) {
        return transforms.stream().filter(transform -> !isEmpty(transform)).toList();
    }
}
