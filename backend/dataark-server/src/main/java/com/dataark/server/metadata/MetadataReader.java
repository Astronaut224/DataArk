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

    /**
     * 目标表当前行数（只执行固定 SQL {@code SELECT COUNT(*)}）。
     *
     * <p>用途：**判断 Filter 变更是否危险**——ETL 的 Filter 变化不会自动清理按旧规则写入的行，
     * 目标表非空时改动过滤条件必须被拦下（ETL-P2-DESIGN §6.3、你的决策 1）。
     */
    long countRows(ConnectionTarget target, String table);
}
