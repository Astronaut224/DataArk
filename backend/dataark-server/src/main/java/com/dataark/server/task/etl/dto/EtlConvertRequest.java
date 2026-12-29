package com.dataark.server.task.etl.dto;

import com.dataark.server.task.dto.EtlTableRequest;
import com.dataark.server.task.spec.ColumnMapping;
import jakarta.validation.Valid;
import java.util.List;

/**
 * 表级编辑方式转换请求（T07，只读，不落库）。
 *
 * <p>{@code targetMode} 的取值限定为 {@code BUILDER}/{@code SQL}：
 * <ul>
 *   <li>构建器 → SQL：根据当前列映射、计算列 AST 与过滤 AST 生成规范 SQL；</li>
 *   <li>SQL → 构建器：按 SQL 派生结果重建列映射、计算列 AST 与过滤 AST。</li>
 * </ul>
 *
 * @param columns 当前路由的列映射（构建器输入时使用）
 * @param etl     当前路由的 ETL 配置（含输入模式与 SQL 原文）
 */
public record EtlConvertRequest(
        String sourceDatasourceId,
        String sinkDatasourceId,
        String sourceTable,
        String sinkTable,
        String targetMode,
        List<ColumnMapping> columns,
        @Valid EtlTableRequest etl) {
}
