package com.dataark.server.metadata;

import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.api.ErrorCodes;
import com.dataark.server.datasource.DataSourceType;
import com.dataark.server.datasource.probe.ConnectionTarget;
import com.dataark.server.datasource.probe.JdbcUrls;
import com.dataark.server.datasource.probe.ProbeErrorDescriber;
import com.dataark.server.datasource.probe.ProbeProperties;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * 基于 JDBC 的只读元数据读取器（MySQL 与 Doris 共用 information_schema / MySQL 协议）。
 *
 * <p>读取顺序：
 * <ol>
 *   <li>表列表：{@code information_schema.tables}（库名来自数据源配置，永远参数化绑定）；</li>
 *   <li>表结构：{@code information_schema.columns}；MySQL 额外读 {@code statistics} 得到索引；</li>
 *   <li>Doris 额外执行 {@code SHOW CREATE TABLE} 解析 Key 模型（标识符已白名单校验）。</li>
 * </ol>
 *
 * <p>兼容性策略：Doris 的 information_schema 实现与 MySQL 有差异（例如可能没有
 * {@code ENGINE}、{@code COLUMN_TYPE}、{@code COLUMN_KEY} 列）。因此对这类"可选列"
 * 采用「先查完整列，SQL 失败再降级到最小列集」的方式，避免整个接口因个别列缺失而失败。
 *
 * <p>安全：只执行固定 SQL；失败原因经 {@link ProbeErrorDescriber} 脱敏。
 */
@Component
public class JdbcMetadataReader implements MetadataReader {

    private static final Logger log = LoggerFactory.getLogger(JdbcMetadataReader.class);

    /** 列数上限：避免超宽表把响应撑爆。 */
    static final int MAX_COLUMNS = 500;

    private final ProbeProperties properties;

    public JdbcMetadataReader(ProbeProperties properties) {
        this.properties = properties;
    }

    @Override
    public List<TableInfo> listTables(ConnectionTarget target) {
        String sql = """
                SELECT table_name, table_type, table_comment, table_rows
                  FROM information_schema.tables
                 WHERE table_schema = ?
                 ORDER BY table_name
                """;
        return withConnection(target, connection -> {
            List<TableInfo> tables = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setQueryTimeout(queryTimeoutSeconds());
                statement.setString(1, target.database());
                try (ResultSet rs = statement.executeQuery()) {
                    while (rs.next()) {
                        String name = rs.getString("table_name");
                        String type = rs.getString("table_type");
                        String comment = rs.getString("table_comment");
                        long rows = rs.getLong("table_rows");
                        boolean rowsMissing = rs.wasNull();
                        tables.add(new TableInfo(name, type, comment, rowsMissing ? null : rows));
                    }
                }
            }
            return List.copyOf(tables);
        });
    }

    @Override
    public TableSchema readTable(ConnectionTarget target, String table) {
        SqlIdentifiers.requireIdentifier(table, "表名");
        return withConnection(target, connection -> {
            TableMeta meta = readTableMeta(connection, target.database(), table)
                    .orElseThrow(() -> ApiException.notFound("表不存在: " + table));

            List<ColumnInfo> columns = readColumns(connection, target.database(), table);
            boolean truncated = columns.size() >= MAX_COLUMNS;

            List<IndexInfo> indexes = new ArrayList<>();
            DorisKeyModel keyModel = null;
            String ddl = null;

            if (target.type() == DataSourceType.DORIS) {
                ddl = readDdl(connection, target.database(), table);
                keyModel = DorisDefinitionParser.parse(ddl).orElse(null);
            } else {
                indexes = readIndexes(connection, target.database(), table);
            }

            return new TableSchema(
                    target.database(),
                    table,
                    meta.tableType(),
                    meta.comment(),
                    meta.engine(),
                    columns,
                    List.copyOf(indexes),
                    keyModel,
                    ddl,
                    truncated);
        });
    }

    private Optional<TableMeta> readTableMeta(Connection connection, String database, String table) throws SQLException {
        try {
            return queryTableMeta(connection, database, table, true);
        } catch (SQLException e) {
            log.debug("information_schema.tables 缺少 ENGINE 列，降级查询（database={}, table={}）", database, table, e);
            return queryTableMeta(connection, database, table, false);
        }
    }

    private Optional<TableMeta> queryTableMeta(
            Connection connection, String database, String table, boolean includeEngine) throws SQLException {
        String engineColumn = includeEngine ? ", engine" : ", NULL AS engine";
        String sql = "SELECT table_type, table_comment" + engineColumn
                + " FROM information_schema.tables WHERE table_schema = ? AND table_name = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setQueryTimeout(queryTimeoutSeconds());
            statement.setString(1, database);
            statement.setString(2, table);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(new TableMeta(
                        rs.getString("table_type"), rs.getString("table_comment"), rs.getString("engine")));
            }
        }
    }

    private List<ColumnInfo> readColumns(Connection connection, String database, String table) throws SQLException {
        try {
            return queryColumns(connection, database, table, true);
        } catch (SQLException e) {
            log.debug("information_schema.columns 缺少 COLUMN_TYPE/COLUMN_KEY 列，降级查询（database={}, table={}）",
                    database, table, e);
            return queryColumns(connection, database, table, false);
        }
    }

    private List<ColumnInfo> queryColumns(
            Connection connection, String database, String table, boolean includeExtendedColumns) throws SQLException {
        String typeColumn = includeExtendedColumns ? "column_type" : "data_type";
        String keyColumn = includeExtendedColumns ? "column_key" : "'' AS column_key";
        String sql = "SELECT column_name, " + typeColumn + " AS data_type_full, is_nullable, column_default, "
                + keyColumn + ", column_comment, ordinal_position"
                + " FROM information_schema.columns WHERE table_schema = ? AND table_name = ?"
                + " ORDER BY ordinal_position LIMIT ?";
        List<ColumnInfo> columns = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setQueryTimeout(queryTimeoutSeconds());
            statement.setString(1, database);
            statement.setString(2, table);
            statement.setInt(3, MAX_COLUMNS);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    columns.add(new ColumnInfo(
                            rs.getString("column_name"),
                            rs.getString("data_type_full"),
                            "YES".equalsIgnoreCase(rs.getString("is_nullable")),
                            rs.getString("column_default"),
                            safeString(rs, "column_key"),
                            safeString(rs, "column_comment"),
                            rs.getInt("ordinal_position")));
                }
            }
        }
        return List.copyOf(columns);
    }

    private List<IndexInfo> readIndexes(Connection connection, String database, String table) throws SQLException {
        String sql = """
                SELECT index_name, non_unique, column_name
                  FROM information_schema.statistics
                 WHERE table_schema = ? AND table_name = ?
                 ORDER BY index_name, seq_in_index
                """;
        Map<String, List<String>> columnsByIndex = new LinkedHashMap<>();
        Map<String, Boolean> uniqueByIndex = new LinkedHashMap<>();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setQueryTimeout(queryTimeoutSeconds());
            statement.setString(1, database);
            statement.setString(2, table);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    String indexName = rs.getString("index_name");
                    uniqueByIndex.putIfAbsent(indexName, rs.getInt("non_unique") == 0);
                    columnsByIndex.computeIfAbsent(indexName, key -> new ArrayList<>())
                            .add(rs.getString("column_name"));
                }
            }
        }
        List<IndexInfo> indexes = new ArrayList<>();
        columnsByIndex.forEach((name, columns) -> indexes.add(
                new IndexInfo(name, Boolean.TRUE.equals(uniqueByIndex.get(name)), List.copyOf(columns))));
        return indexes;
    }

    private String readDdl(Connection connection, String database, String table) throws SQLException {
        String sql = "SHOW CREATE TABLE " + SqlIdentifiers.quote(database) + "." + SqlIdentifiers.quote(table);
        try (Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(queryTimeoutSeconds());
            try (ResultSet rs = statement.executeQuery(sql)) {
                if (!rs.next()) {
                    return null;
                }
                // 第一列为表名，第二列为建表语句
                return rs.getString(2);
            }
        }
    }

    /**
     * 单列区间：{@code SELECT MIN(col), MAX(col)}。
     *
     * <p>为什么在这里做：补数/核对的区间是左闭右开，人工填 MAX 会漏最后一行；
     * 让平台代跑一次只读聚合，既避免用户连库写 SQL，也保证建议值与谓词语义一致。
     */
    @Override
    public long countRows(ConnectionTarget target, String table) {
        SqlIdentifiers.requireIdentifier(table, "表名");
        return withConnection(target, connection -> {
            String sql = "SELECT COUNT(*) AS row_count FROM `" + target.database() + "`.`" + table + "`";
            try (Statement statement = connection.createStatement()) {
                statement.setQueryTimeout(queryTimeoutSeconds());
                try (ResultSet rs = statement.executeQuery(sql)) {
                    if (!rs.next()) {
                        throw ApiException.badRequest("统计行数失败：" + table);
                    }
                    return rs.getLong("row_count");
                }
            }
        });
    }

    public TableBounds bounds(ConnectionTarget target, String table, String column) {
        SqlIdentifiers.requireIdentifier(table, "表名");
        SqlIdentifiers.requireIdentifier(column, "列名");
        return withConnection(target, connection -> {
            String dataType = readColumnDataType(connection, target.database(), table, column);
            String kind = kindOf(dataType);

            String sql = "SELECT MIN(`" + column + "`) AS min_value, MAX(`" + column + "`) AS max_value"
                    + " FROM `" + target.database() + "`.`" + table + "`";
            String min;
            String max;
            try (Statement statement = connection.createStatement()) {
                statement.setQueryTimeout(queryTimeoutSeconds());
                try (ResultSet rs = statement.executeQuery(sql)) {
                    if (!rs.next()) {
                        throw ApiException.badRequest("查询区间失败：" + table);
                    }
                    min = rs.getString("min_value");
                    max = rs.getString("max_value");
                }
            }
            if (min == null && max == null) {
                throw ApiException.badRequest("表 " + table + " 没有数据，无法给出区间");
            }

            String suggestedStart = null;
            String suggestedEnd = null;
            if ("NUMBER".equals(kind)) {
                String[] range = BoundSuggestions.numeric(min, max);
                if (range != null) {
                    suggestedStart = range[0];
                    suggestedEnd = range[1];
                }
            } else if ("TIME".equals(kind)) {
                String[] range = BoundSuggestions.time(min, max);
                if (range != null) {
                    suggestedStart = range[0];
                    suggestedEnd = range[1];
                }
            }
            return new TableBounds(table, column, kind, min, max, suggestedStart, suggestedEnd,
                    readRowEstimate(connection, target.database(), table));
        });
    }

    /** 由 MySQL 列类型判定区间类型：数字 / 时间 / 其他（其他不给建议值，只回原始 MIN/MAX）。 */
    static String kindOf(String dataType) {
        String base = dataType == null ? "" : dataType.toLowerCase(Locale.ROOT).trim();
        int paren = base.indexOf('(');
        if (paren > 0) {
            base = base.substring(0, paren).trim();
        }
        if (base.endsWith("unsigned")) {
            base = base.substring(0, base.length() - "unsigned".length()).trim();
        }
        return switch (base) {
            case "tinyint", "smallint", "mediumint", "int", "integer", "bigint",
                 "decimal", "numeric", "float", "double", "real" -> "NUMBER";
            case "date", "datetime", "timestamp" -> "TIME";
            default -> "OTHER";
        };
    }

    private String readColumnDataType(Connection connection, String database, String table, String column)
            throws SQLException {
        String sql = """
                SELECT data_type
                  FROM information_schema.columns
                 WHERE table_schema = ? AND table_name = ? AND column_name = ?
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setQueryTimeout(queryTimeoutSeconds());
            statement.setString(1, database);
            statement.setString(2, table);
            statement.setString(3, column);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    throw ApiException.notFound("列不存在：" + table + "." + column);
                }
                return rs.getString(1);
            }
        }
    }

    private Long readRowEstimate(Connection connection, String database, String table) throws SQLException {
        String sql = "SELECT table_rows FROM information_schema.tables WHERE table_schema = ? AND table_name = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setQueryTimeout(queryTimeoutSeconds());
            statement.setString(1, database);
            statement.setString(2, table);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                long rows = rs.getLong(1);
                return rs.wasNull() ? null : rows;
            }
        }
    }

    private <T> T withConnection(ConnectionTarget target, JdbcWork<T> work) {        String url = JdbcUrls.build(target.host(), target.port(), target.database(), properties);
        Properties connectionProperties = new Properties();
        connectionProperties.setProperty("user", target.username());
        connectionProperties.setProperty("password", target.password());
        try (Connection connection = DriverManager.getConnection(url, connectionProperties)) {
            return work.run(connection);
        } catch (SQLException e) {
            throw new ApiException(
                    HttpStatus.BAD_GATEWAY,
                    ErrorCodes.METADATA_READ_FAILED,
                    "读取元数据失败：" + ProbeErrorDescriber.describe(e));
        }
    }

    private int queryTimeoutSeconds() {
        return Math.max(1, properties.readTimeoutMs() / 1000);
    }

    private static String safeString(ResultSet rs, String column) throws SQLException {
        String value = rs.getString(column);
        return value == null ? "" : value;
    }

    @FunctionalInterface
    private interface JdbcWork<T> {
        T run(Connection connection) throws SQLException;
    }

    private record TableMeta(String tableType, String comment, String engine) {
    }
}
