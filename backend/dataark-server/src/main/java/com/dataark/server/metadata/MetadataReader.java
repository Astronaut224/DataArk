package com.dataark.server.metadata;

import com.dataark.server.datasource.probe.ConnectionTarget;
import java.util.List;

/**
 * 元数据只读读取器。
 *
 * <p>实现必须是纯只读查询：不建表、不改表、不写入；不允许执行用户传入的任意 SQL。
 */
public interface MetadataReader {

    List<TableInfo> listTables(ConnectionTarget target);

    TableSchema readTable(ConnectionTarget target, String table);

    /**
     * 单列取值区间（补数/核对「一键填充区间」用）。
     *
     * <p>只执行固定 SQL：{@code SELECT MIN(col), MAX(col)}，列名与表名均经白名单校验。
     */
    TableBounds bounds(ConnectionTarget target, String table, String column);
}
