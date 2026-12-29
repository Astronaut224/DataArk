package com.dataark.engine.flinksql;

/**
 * 生成 Flink DDL 所需的数据源展示信息（**不含口令**）。
 *
 * <p>预览/离线编译的口令固定使用掩码；真实口令只在后续运行期渲染中使用。
 */
public record FlinkSqlDatasource(
        String host,
        int port,
        Integer httpPort,
        String database,
        String username) {
}
