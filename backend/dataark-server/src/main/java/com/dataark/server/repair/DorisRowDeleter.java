package com.dataark.server.repair;

import com.dataark.server.datasource.DataSourceRecord;
import java.util.List;

/**
 * 目标端（Doris）按主键删除行（B29）。
 *
 * <p>抽象成接口不是"为了以后换实现"，而是为了让**危险操作可测**：
 * 测试可以替换它来断言"删了哪些键、分了几块、SQL 是否参数化"，
 * 而不必真的连一个 Doris。
 */
public interface DorisRowDeleter {

    /**
     * 按主键删除行（分块执行）。
     *
     * @param table      目标表 {@code db.table}（调用方已校验标识符）
     * @param keyColumns 键列（顺序与 {@code keyValues} 内层列表一致）
     * @param keyValues  要删除的键值（原始字符串；实现负责安全转换）
     * @param chunkSize  每批最多多少个键（避免单条 SQL 过大）
     * @return 各批影响行数之和
     */
    int deleteByKeys(DataSourceRecord sink, String password, String table,
                     List<String> keyColumns, List<List<String>> keyValues, int chunkSize);
}
