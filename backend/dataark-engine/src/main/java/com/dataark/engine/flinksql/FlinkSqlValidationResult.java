package com.dataark.engine.flinksql;

import java.util.List;

/**
 * 草稿校验结果。
 *
 * @param status    四态之一
 * @param problems  一次收集到的全部问题（静态 + L4 可识别问题）
 * @param query     仅静态校验通过时返回的规范化查询模型
 * @param previewSql 仅静态校验通过时返回的脱敏生成 SQL
 * @param l4        L4 结论；静态未通过时为 {@code null}（未执行）
 */
public record FlinkSqlValidationResult(
        FlinkSqlStatus status,
        List<FlinkSqlProblem> problems,
        FlinkSqlQuery query,
        String previewSql,
        FlinkSqlCompileResult l4) {
}
