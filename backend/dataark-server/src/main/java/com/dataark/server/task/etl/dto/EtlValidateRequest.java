package com.dataark.server.task.etl.dto;

import com.dataark.server.task.dto.ComputedColumnRequest;
import com.dataark.server.task.dto.FilterRequest;
import jakarta.validation.Valid;
import java.util.List;

/**
 * 试算/校验请求（**不落库**，只做校验与预览）。
 *
 * @param sourceDatasourceId  源数据源
 * @param sinkDatasourceId    目标数据源
 * @param sourceTable         源表 {@code db.table}
 * @param sinkTable           目标表 {@code db.table}
 * @param computedColumns     计算列（AST JSON）
 * @param filter              过滤条件
 * @param expressionAstVersion AST 结构版本（为空取当前）
 * @param sampleTrial         是否做**样本数据试算**（会真的查一次源库，只读、限行）
 * @param sampleLimit         样本行数（为空取默认；有硬上限）
 */
public record EtlValidateRequest(
        String sourceDatasourceId,
        String sinkDatasourceId,
        String sourceTable,
        String sinkTable,
        @Valid List<ComputedColumnRequest> computedColumns,
        FilterRequest filter,
        Integer expressionAstVersion,
        Boolean sampleTrial,
        Integer sampleLimit,
        String inputMode,
        String sqlText) {

    /** 兼容构造：旧客户端不带 SQL 输入字段。 */
    public EtlValidateRequest(String sourceDatasourceId, String sinkDatasourceId,
                              String sourceTable, String sinkTable,
                              List<ComputedColumnRequest> computedColumns,
                              FilterRequest filter, Integer expressionAstVersion,
                              Boolean sampleTrial, Integer sampleLimit) {
        this(sourceDatasourceId, sinkDatasourceId, sourceTable, sinkTable,
                computedColumns, filter, expressionAstVersion, sampleTrial, sampleLimit,
                null, null);
    }
}
