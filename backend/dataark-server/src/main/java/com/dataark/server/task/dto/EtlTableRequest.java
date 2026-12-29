package com.dataark.server.task.dto;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.Valid;
import java.util.List;

/**
 * 单表的 ETL 配置请求。
 *
 * @param computedColumns       计算列（顺序即 projection 顺序）
 * @param filter                行过滤；为空表示不过滤
 * @param expressionAstVersion  AST 结构版本（为空按当前版本）；客户端不应随意指定
 */
public record EtlTableRequest(
        @Valid List<ComputedColumnRequest> computedColumns,
        FilterRequest filter,
        Integer expressionAstVersion,
        String inputMode,
        String sqlText) {

    /** 兼容构造：旧客户端只发构建器字段。 */
    public EtlTableRequest(List<ComputedColumnRequest> computedColumns, FilterRequest filter,
                           Integer expressionAstVersion) {
        this(computedColumns, filter, expressionAstVersion, null, null);
    }
}
