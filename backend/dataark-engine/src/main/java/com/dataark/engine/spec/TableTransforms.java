package com.dataark.engine.spec;

import java.util.List;

/**
 * transform（字段投影）的判定工具。
 *
 * <p>为什么需要它：Flink CDC 3.7 会把 {@code transform.projection} 交给 Calcite 校验，
 * 且 {@code TransformParser} 显式设置了 {@code SqlParser.Config.withCaseSensitive(true)}。
 * 于是**混合大小写列名**（如 {@code plan_finish_Time}）在源库不允许改名时必然失败：
 *
 * <pre>
 * CalciteContextException: Column 'plan_finish_Time' not found in any table
 * Suppressed: Referenced column plan_finish_Time is not present in original table.
 * </pre>
 *
 * <p>全列直通（选择所有列、且没有改名）时，projection 纯属冗余——不写它，Flink CDC 会直接
 * 透传源表 schema，根本不经过 SQL 解析，这类问题从根上消失。
 */
public final class TableTransforms {

    private TableTransforms() {
    }

    /**
     * 是否「全列直通且无改名」。
     *
     * <p>判定要求严格：列数相同、**顺序相同**、名字逐字相同（大小写敏感）、且无改名。
     * 顺序也算，因为 projection 的顺序决定写入顺序，顺序不同就不能当作冗余省略。
     *
     * @param projections       transform 的列投影
     * @param sourceColumnNames 源表列名（按表结构顺序）
     */
    public static boolean isIdentityAndComplete(
            List<ColumnProjection> projections, List<String> sourceColumnNames) {
        if (projections == null || sourceColumnNames == null || projections.isEmpty()) {
            return false;
        }
        if (projections.size() != sourceColumnNames.size()) {
            return false;
        }
        for (int i = 0; i < projections.size(); i++) {
            ColumnProjection projection = projections.get(i);
            if (projection == null || projection.sourceColumn() == null) {
                return false;
            }
            if (!projection.sourceColumn().equals(sourceColumnNames.get(i))) {
                return false;
            }
            if (projection.renamed()) {
                return false;
            }
        }
        return true;
    }
}
