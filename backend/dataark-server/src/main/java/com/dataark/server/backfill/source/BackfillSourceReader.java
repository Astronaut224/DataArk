package com.dataark.server.backfill.source;

import java.util.List;
import java.util.Map;

/**
 * 历史数据读取器：**只读**，按分片读取源表数据。
 *
 * <p>抽成接口的目的：服务层测试可注入假实现，不必真连 MySQL；生产实现见
 * {@link JdbcBackfillSourceReader}。
 */
public interface BackfillSourceReader {

    /**
     * 读取一个分片的数据，按 {@code batchSize} 分批回调，避免大分片撑爆内存。
     *
     * @param request  分片读取请求
     * @param consumer 每批数据的消费者（行数据按**目标列名**组织，便于直接 Stream Load）
     * @return 该分片读到的总行数
     */
    long read(ShardReadRequest request, RowBatchConsumer consumer);

    /** 分片读取请求。 */
    record ShardReadRequest(
            String jdbcUrl,
            String username,
            String password,
            String database,
            String table,
            String predicate,
            /**
             * 排序/切分列：必须按它排序读取，保证**同一分片每次重试的批次边界一致**。
             *
             * <p>为什么必须确定性：Stream Load 的 label 按「分片 + 批次序号」生成，
             * 重试时只有批次内容一致，label 去重才等价于幂等重试（否则会张冠李戴地丢数据）。
             */
            String orderByColumn,
            List<ColumnPair> columns,
            /** ETL 计算列（P3）：平台渲染好的 MySQL 表达式，运行时原样使用，**不再重算**。 */
            List<ComputedColumn> computedColumns,
            /** ETL 行过滤（P3）：MySQL 表达式，追加在分片谓词之后；null 表示无过滤。 */
            String filterText,
            int batchSize) {

        /** 兼容构造：非 ETL 任务走这条路（字段全为 null/空），行为与改造前一致。 */
        public ShardReadRequest(String jdbcUrl, String username, String password, String database,
                                String table, String predicate, String orderByColumn,
                                List<ColumnPair> columns, int batchSize) {
            this(jdbcUrl, username, password, database, table, predicate, orderByColumn, columns,
                    List.of(), null, batchSize);
        }

        public boolean hasEtl() {
            return (computedColumns != null && !computedColumns.isEmpty())
                    || (filterText != null && !filterText.isBlank());
        }
    }

    /**
     * 计算列：目标列名 + 平台渲染的 MySQL 表达式。
     *
     * @param sinkColumn 目标列（Stream Load 的行 key）
     * @param mysqlText  {@code MysqlRenderer} 产出的表达式；**不接受任何用户拼接的 SQL 片段**
     */
    record ComputedColumn(String sinkColumn, String mysqlText) {
    }

    /**
     * 列映射：源列 → 目标列。
     *
     * @param sourceColumn 源表列名
     * @param sinkColumn   目标表列名（Stream Load 的 JSON key）
     */
    record ColumnPair(String sourceColumn, String sinkColumn) {
    }

    @FunctionalInterface
    interface RowBatchConsumer {
        /**
         * @param rows 一批行；key 为**目标列名**，value 为原始类型（时间用字符串，便于 Stream Load）
         */
        void accept(List<Map<String, Object>> rows);
    }
}
