package com.dataark.engine.flinksql;

/** 引擎侧输入列（由服务端从表元数据映射，不带任何连接信息）。 */
public record FlinkSqlColumnSpec(String name, String dataType, boolean nullable) {
}
