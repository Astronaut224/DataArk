package com.dataark.server.backfill.source;

import com.dataark.server.metadata.SqlIdentifiers;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * JDBC 只读实现：{@code SELECT 列... FROM db.table WHERE <平台生成的 predicate>}。
 *
 * <p>安全约定：
 * <ul>
 *   <li>库名/表名/列名全部过白名单校验并反引号包裹；</li>
 *   <li>{@code predicate} 只能来自 {@code BackfillPlanner}（列名 + 字面量），不接受外部 SQL 片段；</li>
 *   <li>不使用多语句、不执行任何 DML；连接为只读（{@code readOnly=true}）。</li>
 * </ul>
 */
public class JdbcBackfillSourceReader implements BackfillSourceReader {

    private static final DateTimeFormatter TS_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    @Override
    public long read(ShardReadRequest request, RowBatchConsumer consumer) {
        SqlIdentifiers.requireIdentifier(request.database(), "库名");
        SqlIdentifiers.requireIdentifier(request.table(), "表名");

        boolean allColumns = request.columns() == null || request.columns().isEmpty();
        StringBuilder columnList = new StringBuilder();
        if (!allColumns) {
            for (ColumnPair pair : request.columns()) {
                if (!columnList.isEmpty()) {
                    columnList.append(", ");
                }
                columnList.append(SqlIdentifiers.quote(SqlIdentifiers.requireIdentifier(pair.sourceColumn(), "源列")));
            }
        }
        String projection = allColumns ? "*" : columnList.toString();
        // ETL 计算列：表达式文本来自作业创建时固化的快照（MysqlRenderer 产出），此处只做拼接，
        // **不在执行期重新渲染**——否则"运行中改配置"会让同一作业前后两个分片用不同规则。
        if (request.computedColumns() != null && !request.computedColumns().isEmpty()) {
            StringBuilder withComputed = new StringBuilder(projection);
            for (ComputedColumn computed : request.computedColumns()) {
                SqlIdentifiers.requireIdentifier(computed.sinkColumn(), "目标列");
                withComputed.append(", ").append(computed.mysqlText())
                        .append(" AS ").append(SqlIdentifiers.quote(computed.sinkColumn()));
            }
            projection = withComputed.toString();
        }
        String sql = "SELECT " + projection + " FROM "
                + SqlIdentifiers.quote(request.database()) + "." + SqlIdentifiers.quote(request.table())
                + " WHERE " + predicate(request)
                // 必须确定性排序：批次边界稳定才能让「label = 分片 + 批次序号」在重试时保持幂等
                + " ORDER BY " + SqlIdentifiers.quote(
                        SqlIdentifiers.requireIdentifier(request.orderByColumn(), "排序列"));

        long total = 0;
        try (Connection connection = open(request)) {
            connection.setReadOnly(true);
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setFetchSize(request.batchSize());
                try (ResultSet rs = statement.executeQuery()) {
                    List<Map<String, Object>> batch = new ArrayList<>(request.batchSize());
                    while (rs.next()) {
                        Map<String, Object> row = new LinkedHashMap<>();
                        int index = 1;
                        if (allColumns) {
                            // 未给列映射：按结果集元数据取列名，源列名即目标列名
                            ResultSetMetaData meta = rs.getMetaData();
                            for (int column = 1; column <= meta.getColumnCount(); column++) {
                                row.put(meta.getColumnLabel(column), normalize(rs.getObject(index++)));
                            }
                        } else {
                            for (ColumnPair pair : request.columns()) {
                                row.put(pair.sinkColumn(), normalize(rs.getObject(index++)));
                            }
                        }
                        if (request.computedColumns() != null) {
                            for (ComputedColumn computed : request.computedColumns()) {
                                row.put(computed.sinkColumn(), normalize(rs.getObject(index++)));
                            }
                        }
                        batch.add(row);
                        total++;
                        if (batch.size() >= request.batchSize()) {
                            consumer.accept(List.copyOf(batch));
                            batch.clear();
                        }
                    }
                    if (!batch.isEmpty()) {
                        consumer.accept(List.copyOf(batch));
                    }
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取分片失败：" + e.getMessage(), e);
        }
        return total;
    }

    /**
     * 分片谓词 + ETL 行过滤。
     *
     * <p>顺序与语义：分片谓词始终在最前（作用在主键/时间列上，保证走索引），
     * filter 用括号整体追加，避免 `A OR B AND C` 这类优先级歧义。
     */
    public static String predicate(ShardReadRequest request) {
        String shardPredicate = "(" + request.predicate() + ")";
        if (request.filterText() == null || request.filterText().isBlank()) {
            return shardPredicate;
        }
        return shardPredicate + " AND (" + request.filterText() + ")";
    }

    private Connection open(ShardReadRequest request) throws SQLException {
        Properties properties = new Properties();
        properties.setProperty("user", request.username());
        properties.setProperty("password", request.password());
        // MySQL 8 非 TLS 需要允许取公钥（与 CDC 侧一致）
        properties.setProperty("allowPublicKeyRetrieval", "true");
        properties.setProperty("useSSL", "false");
        return DriverManager.getConnection(request.jdbcUrl(), properties);
    }

    /** 时间统一成 Stream Load 友好的字符串，其余保持原始类型（JSON 序列化交给上层）。 */
    static Object normalize(Object value) {
        if (value instanceof Timestamp timestamp) {
            return timestamp.toLocalDateTime().format(TS_FORMAT);
        }
        if (value instanceof java.time.LocalDateTime localDateTime) {
            return localDateTime.format(TS_FORMAT);
        }
        if (value instanceof java.time.LocalDate localDate) {
            return localDate.toString();
        }
        return value;
    }
}
