package com.dataark.server.reconcile;

import com.dataark.server.datasource.DataSourceRecord;
import com.dataark.server.datasource.MysqlJdbcUrls;
import com.dataark.server.metadata.SqlIdentifiers;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * JDBC 实现：源端 MySQL 与目标端 Doris 都走 MySQL 协议。
 *
 * <p>安全约束：
 * <ul>
 *   <li>库名/表名/列名一律过 {@link SqlIdentifiers} 白名单并加反引号；</li>
 *   <li>范围条件只接受 {@code BackfillPlanner} 生成好的谓词（不接受任何外部 SQL 片段）；</li>
 *   <li>连接设 {@code readOnly}，只执行一条 {@code SELECT}。</li>
 * </ul>
 */
public class JdbcReconcileRowSource implements StreamingReconcileRowSource {

    private static final Logger log = LoggerFactory.getLogger(JdbcReconcileRowSource.class);
    private static final int QUERY_TIMEOUT_SECONDS = 600;

    /**
     * 流式读的取数方式（S2 内存专项）。
     *
     * <p>{@code Integer.MIN_VALUE} 是 MySQL Connector/J 的约定：「不要缓冲整个结果集，逐行从网络读」。
     * 这是本改造能真正省内存的前提——只把平台侧的 List 去掉、却让驱动在客户端把结果集全缓冲起来，
     * 堆照样会涨（而且从代码上完全看不出来）。MySQL 与 Doris 都走 MySQL 协议，客户端行为一致。
     */
    private static final int STREAM_FETCH_SIZE = Integer.MIN_VALUE;

    /**
     * 扫描一侧数据（兼容入口：物化成一个 List）。
     *
     * <p>核对主流程走 {@link #scanInto}；这个方法是既有调用方与单测的兼容路径，
     * 与流式实现共用同一段 SQL 与同一套截断判定，不会出现两套语义。
     */
    @Override
    public ScanResult scan(ScanRequest request) {
        List<ScannedRow> rows = new ArrayList<>();
        boolean truncated = scanInto(request, row -> {
            rows.add(row);
            return true;
        });
        return new ScanResult(List.copyOf(rows), truncated);
    }

    @Override
    public boolean scanInto(ScanRequest request, RowConsumer consumer) {
        List<String> columns = columnsOf(request);
        String sql = buildSql(request, columns);
        int keyCount = request.keyColumns().size();
        try (Connection connection = open(request.datasource(), request.password());
             Statement statement = connection.createStatement()) {
            connection.setReadOnly(true);
            statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            statement.setFetchSize(STREAM_FETCH_SIZE);
            try (ResultSet resultSet = statement.executeQuery(sql)) {
                int delivered = 0;
                while (resultSet.next()) {
                    if (delivered >= request.maxKeys()) {
                        // SQL 带 LIMIT maxKeys+1：能取到第 maxKeys+1 行即说明被截断
                        return true;
                    }
                    delivered++;
                    if (!consumer.accept(rowOf(resultSet, columns, keyCount))) {
                        return false;
                    }
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取核对数据失败（" + request.qualifiedTable() + "）："
                    + e.getMessage(), e);
        }
        return false;
    }

    /** 参与取数的列：键列在前（保持既有列序，行哈希与逐列比对都依赖这个顺序）。 */
    private static List<String> columnsOf(ScanRequest request) {
        List<String> columns = new ArrayList<>(request.keyColumns());
        for (String column : request.valueColumns()) {
            if (!columns.contains(column)) {
                columns.add(column);
            }
        }
        return columns;
    }

    /** 把当前结果集行转成 {@link ScannedRow}（值里允许 NULL，因此不能用 List.copyOf）。 */
    private static ScannedRow rowOf(ResultSet resultSet, List<String> columns, int keyCount) throws SQLException {
        List<String> values = new ArrayList<>(columns.size());
        for (int index = 1; index <= columns.size(); index++) {
            values.add(ValueNormalizer.normalize(resultSet.getObject(index)));
        }
        return toRow(values.subList(0, keyCount), values);
    }

    @Override
    public RangeBounds bounds(BoundsRequest request) {
        String column = SqlIdentifiers.requireIdentifier(request.column(), "范围列");
        // 不吃 LIMIT：要的就是全表极值。可能是一次全表扫，属预期代价（分片规划只做一次）
        String sql = "SELECT MIN(" + SqlIdentifiers.quote(column) + "), MAX("
                + SqlIdentifiers.quote(column) + ") FROM "
                + SqlIdentifiers.requireQualifiedTable(request.qualifiedTable(), "核对表名");
        try (Connection connection = open(request.datasource(), request.password());
             Statement statement = connection.createStatement()) {
            connection.setReadOnly(true);
            statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            try (ResultSet resultSet = statement.executeQuery(sql)) {
                if (!resultSet.next()) {
                    return new RangeBounds(null, null);
                }
                return new RangeBounds(
                        ValueNormalizer.normalize(resultSet.getObject(1)),
                        ValueNormalizer.normalize(resultSet.getObject(2)));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取范围列边界失败（" + request.qualifiedTable()
                    + "." + column + "）：" + e.getMessage(), e);
        }
    }

    static String buildSql(ScanRequest request, List<String> columns) {
        StringBuilder sql = new StringBuilder("SELECT ");
        for (int index = 0; index < columns.size(); index++) {
            if (index > 0) {
                sql.append(", ");
            }
            String column = columns.get(index);
            String expression = request.projectionOf(column);
            if (expression == null || expression.isBlank()) {
                // 直通列：与 P4 之前逐字符一致（金样测试锁定）
                sql.append(SqlIdentifiers.quote(column));
            } else {
                // 计算列：让**源库按同一份 AST 快照**算出期望值，别名用目标列名。
                // expression 只可能来自 ExpressionCompiler 的 mysqlText（见 ScanRequest 注释）。
                sql.append(expression).append(" AS ").append(SqlIdentifiers.quote(column));
            }
        }
        sql.append(" FROM ").append(SqlIdentifiers.requireQualifiedTable(
                request.qualifiedTable(), "核对表名"));
        if (request.predicate() != null && !request.predicate().isBlank()) {
            sql.append(" WHERE ").append(request.predicate());
        }
        // 必须按组合键排序：截断时两侧才会落在**同一键前缀**上，
        // 「缺失/多余」才有意义（否则各取任意 N 行，会报出大量假差异）。
        sql.append(" ORDER BY ");
        for (int index = 0; index < request.keyColumns().size(); index++) {
            if (index > 0) {
                sql.append(", ");
            }
            sql.append(SqlIdentifiers.quote(request.keyColumns().get(index)));
        }
        // 多取一条用于判断截断
        sql.append(" LIMIT ").append(request.maxKeys() + 1);
        return sql.toString();
    }

    /** 组合键文本：{@code k1=1|k2=abc}，null 用 {@code <null>} 标出，便于直接拿去两边回查。 */
    /**
     * 组装一行扫描结果。
     *
     * <p>**不能用 {@code List.copyOf(values)}**：它拒绝 null 元素，而 NULL 是可空列的正常取值
     * （{@link ValueNormalizer#normalize} 对 NULL 原样返回 null）。一旦某行在键或比对列上有 NULL，
     * 整片核对会抛 {@code NullPointerException} 而失败——现场 2026-12-04 的
     * 「部分分片未完成…首个失败原因：NullPointerException」正是如此。
     *
     * <p>这里用 unmodifiableList 包住调用方新建的列表：既不可变，又允许 null。
     */
    static ScannedRow toRow(List<String> keyValues, List<String> values) {
        return new ScannedRow(
                keyText(keyValues),
                ValueNormalizer.hashOf(values),
                java.util.Collections.unmodifiableList(new ArrayList<>(values)));
    }

    /**
     * 组合键文本：{@code 1=v1|2=v2}，用于展示与"同键两行"匹配。
     *
     * <p><b>必须转义</b>（2026-12-11 修）：早期实现直接把值拼进 {@code |} 分隔的串，
     * 两列键 {@code ("a|2=b", "c")} 与 {@code ("a", "b|2=c")} 都会得到 {@code 1=a|2=b|2=c}——
     * 两个**不同的键**被当成同一个键，结果是核对把"键集合不一致"报成一致（静默漏报）。
     *
     * <p>转义规则：值里的 {@code \} → {@code \\}、{@code |} → {@code \|}；
     * NULL 用 {@code \N}（不是 {@code <null>}——字面量 {@code "<null>"} 是合法字符串值，会撞车）。
     */
    static String keyText(List<String> keyValues) {
        StringBuilder text = new StringBuilder();
        for (int index = 0; index < keyValues.size(); index++) {
            if (index > 0) {
                text.append('|');
            }
            text.append(index + 1).append('=');
            String value = keyValues.get(index);
            if (value == null) {
                text.append("\\N");
                continue;
            }
            for (int position = 0; position < value.length(); position++) {
                char current = value.charAt(position);
                if (current == '\\' || current == '|') {
                    text.append('\\');
                }
                text.append(current);
            }
        }
        return text.toString();
    }

    private static Connection open(DataSourceRecord datasource, String password) throws SQLException {
        // 统一 URL 构造器：库名不加反引号（JDBC URL 路径不是 SQL 标识符），时区策略与补数一致
        String url = MysqlJdbcUrls.build(datasource.host(), datasource.port(), datasource.database());
        Properties properties = new Properties();
        properties.setProperty("user", datasource.username());
        properties.setProperty("password", password == null ? "" : password);
        log.debug("核对读取连接 {}:{}/{}", datasource.host(), datasource.port(), datasource.database());
        return DriverManager.getConnection(url, properties);
    }
}
