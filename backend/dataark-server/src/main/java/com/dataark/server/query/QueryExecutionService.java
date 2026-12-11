package com.dataark.server.query;

import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.api.ErrorCodes;
import com.dataark.server.common.audit.ActorContext;
import com.dataark.server.common.audit.AuditLogRepository;
import com.dataark.server.datasource.ConnectionTargetGuard;
import com.dataark.server.datasource.DataSourceRecord;
import com.dataark.server.datasource.DataSourceRepository;
import com.dataark.server.datasource.MysqlJdbcUrls;
import com.dataark.server.metadata.MetadataService;
import com.dataark.server.metadata.TableSchema;
import com.dataark.server.query.dto.QueryColumn;
import com.dataark.server.query.dto.QueryResult;
import com.dataark.server.query.dto.RunQueryRequest;
import com.dataark.server.security.EncryptedSecret;
import com.dataark.server.security.SecretCipher;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * 只读查询与表数据浏览（ADR-0042）。
 *
 * <p>职责边界：<b>只读</b>。任何写操作在 {@link SqlReadOnlyGuard} 就被拒绝；
 * 即便守卫被绕过，连接也是 {@code readOnly=true} 且（MySQL）会话事务只读。
 *
 * <p>资源边界：并发闸门（满了直接 429）、行数上限、查询超时、结果字节上限、单元格截断。
 * 这些不是"优化"，是把"有人手滑 SELECT 了亿级表"限制在可恢复范围内的必要条件。
 */
@Service
public class QueryExecutionService {

    private static final Logger log = LoggerFactory.getLogger(QueryExecutionService.class);

    /** 排序方向只接受这两个词，不接受任何用户字符串拼进 SQL。 */
    private static final Pattern ORDER_DIRECTION = Pattern.compile("^(?i)(ASC|DESC)$");

    /** 表名：与元数据侧一致的标识符白名单（这里再校验一次，绝不信任前端）。 */
    private static final Pattern TABLE_NAME = Pattern.compile("^[A-Za-z0-9_$]{1,64}$");

    private final DataSourceRepository datasourceRepository;
    private final SecretCipher secretCipher;
    private final ConnectionTargetGuard guard;
    private final MetadataService metadataService;
    private final AuditLogRepository auditLogRepository;
    private final QueryProperties properties;
    private final Semaphore concurrencyGate;

    public QueryExecutionService(DataSourceRepository datasourceRepository,
                                 SecretCipher secretCipher,
                                 ConnectionTargetGuard guard,
                                 MetadataService metadataService,
                                 AuditLogRepository auditLogRepository,
                                 QueryProperties properties,
                                 Semaphore queryConcurrencyGate) {
        this.datasourceRepository = datasourceRepository;
        this.secretCipher = secretCipher;
        this.guard = guard;
        this.metadataService = metadataService;
        this.auditLogRepository = auditLogRepository;
        this.properties = properties;
        this.concurrencyGate = queryConcurrencyGate;
    }

    // ------------------------------------------------------------------ 对外入口

    /** 执行一条只读 SQL。 */
    public QueryResult run(String datasourceId, RunQueryRequest request) {
        String sql = SqlReadOnlyGuard.check(request.sql());
        int maxRows = clamp(request.maxRows(), properties.rows(), properties.hardRows());
        int timeout = clamp(request.timeoutSeconds(), properties.timeout(), properties.hardTimeout());
        return withConnection(datasourceId, connection -> {
            QueryResult result = executeOn(connection, sql, maxRows, timeout);
            audit(datasourceId, null, sql, result);
            return result;
        });
    }

    /**
     * 表数据分页浏览。
     *
     * <p>为什么不让前端自己拼 SQL：分页 SQL 要拼接标识符与排序方向，
     * 放在服务端才能保证「表名走白名单、排序列必须真实存在、方向只能是 ASC/DESC」。
     *
     * @param orderBy 排序的**目标列名**；为空时优先用主键（保证翻页稳定），没有主键则不排序并给出提示
     */
    public QueryResult rows(String datasourceId, String table, Integer limit, Integer offset,
                            String orderBy, String direction) {
        String safeTable = requireTable(table);
        int pageSize = clamp(limit, properties.rows(), properties.hardRows());
        int start = offset == null || offset < 0 ? 0 : offset;

        TableSchema schema = metadataService.readTable(datasourceId, safeTable);
        List<String> keys = primaryKeyColumns(schema);
        String sortColumn = resolveSortColumn(schema, orderBy, keys);
        String sortDirection = resolveDirection(direction);

        StringBuilder sql = new StringBuilder("SELECT * FROM ")
                .append(quote(safeTable));
        List<String> warnings = new ArrayList<>();
        if (sortColumn != null) {
            sql.append(" ORDER BY ").append(quote(sortColumn)).append(' ').append(sortDirection);
        } else {
            // 没主键又不指定排序列时，翻页顺序由存储引擎决定，必须如实告诉用户
            warnings.add("该表没有主键且未指定排序列：分页顺序可能不稳定，翻页时可能重复或遗漏行");
        }
        sql.append(" LIMIT ").append(pageSize).append(" OFFSET ").append(start);

        return withConnection(datasourceId, connection -> {
            QueryResult result = executeOn(connection, sql.toString(), pageSize, properties.timeout());
            if (!warnings.isEmpty()) {
                result = new QueryResult(result.columns(), result.rows(), result.rowCount(),
                        result.truncated(), result.elapsedMs(), concat(result.warnings(), warnings));
            }
            audit(datasourceId, safeTable, sql.toString(), result);
            return result;
        });
    }

    // ------------------------------------------------------------------ 执行

    /**
     * 在给定连接上执行并映射结果（包级可见，便于用真实 JDBC 连接做单测）。
     *
     * <p>用 {@code execute} 而不是 {@code executeQuery}：{@code SHOW}/{@code DESC} 也返回结果集，
     * 但用 {@code executeQuery} 在部分驱动上会抛异常。
     */
    QueryResult executeOn(Connection connection, String sql, int maxRows, int timeoutSeconds) {
        long startNanos = System.nanoTime();
        List<String> warnings = new ArrayList<>();
        List<QueryColumn> columns = new ArrayList<>();
        List<List<Object>> rows = new ArrayList<>();
        boolean truncated = false;
        boolean cellTruncated = false;
        int bytes = 0;

        try (Statement statement = connection.createStatement()) {
            // 多取一行用于判断"是不是还有更多"，否则无法区分"刚好这么多"与"被截断"
            statement.setMaxRows(maxRows + 1);
            statement.setQueryTimeout(timeoutSeconds);
            boolean hasResultSet = statement.execute(sql);
            if (!hasResultSet) {
                // 只读语句里出现"无结果集"通常意味着它其实不是查询（例如 SET 类被放行）
                throw new ApiException(HttpStatus.BAD_GATEWAY, ErrorCodes.QUERY_FAILED,
                        "该语句没有返回结果集；本接口只接受只读查询");
            }
            try (ResultSet rs = statement.getResultSet()) {
                ResultSetMetaData meta = rs.getMetaData();
                int columnCount = meta.getColumnCount();
                for (int i = 1; i <= columnCount; i++) {
                    columns.add(new QueryColumn(meta.getColumnLabel(i), meta.getColumnTypeName(i)));
                }
                while (rs.next()) {
                    List<Object> row = new ArrayList<>(columnCount);
                    for (int i = 1; i <= columnCount; i++) {
                        JdbcValueConverter.Cell cell =
                                JdbcValueConverter.convert(rs.getObject(i), properties.cellChars());
                        if (cell.truncated()) {
                            cellTruncated = true;
                        }
                        bytes += estimateBytes(cell.value());
                        row.add(cell.value());
                    }
                    if (bytes > properties.resultBytes()) {
                        truncated = true;
                        warnings.add("结果超过 " + (properties.resultBytes() / 1024 / 1024)
                                + " MB 上限，已提前停止读取");
                        rows.add(row);
                        break;
                    }
                    if (rows.size() >= maxRows) {
                        // 已读满 maxRows，又发现还有一行 ⇒ 结果被截断
                        truncated = true;
                        rows.add(row);
                        break;
                    }
                    rows.add(row);
                }
            }
        } catch (SQLTimeoutException e) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, ErrorCodes.QUERY_FAILED,
                    "查询超时（超过 " + timeoutSeconds + " 秒）：请缩小范围、加过滤条件或提高 LIMIT 后再试");
        } catch (SQLException e) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, ErrorCodes.QUERY_FAILED,
                    describeSqlError(e));
        }

        if (rows.size() > maxRows) {
            rows = new ArrayList<>(rows.subList(0, maxRows));
        }
        if (truncated) {
            warnings.add("仅返回前 " + rows.size() + " 行（单次上限 " + maxRows + " 行），请用 LIMIT/OFFSET 或加过滤条件细化");
        }
        if (cellTruncated) {
            warnings.add("部分单元格内容过长已截断（上限 " + properties.cellChars() + " 字符）");
        }
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
        return new QueryResult(List.copyOf(columns), List.copyOf(rows), rows.size(),
                truncated, elapsedMs, List.copyOf(warnings));
    }

    /** 在受控连接上执行任务：解密口令、打开只读连接、并发闸门、审计。 */
    /**
     * ETL 样本试算：执行**平台自己拼好**的只读 SELECT（不接受用户 SQL）。
     *
     * <p>为什么单独一个入口而不是复用 {@link #run}：{@code run} 面向"用户手写 SQL"，
     * 这里执行的是平台渲染器产出的表达式投影，语义上属于功能内部查询。
     * 但资源边界必须与浏览表数据一致——同一个只读连接、同一个超时、同一个行数上限、
     * 同样的截断标注与审计，避免出现"试算把库拖垮"的旁路。
     *
     * @param label 审计用的标签（形如 {@code etl-preview:db.table}）
     */
    public QueryResult preview(String datasourceId, String label, String sql, Integer limit) {
        int maxRows = clamp(limit, Math.min(properties.rows(), 50), properties.hardRows());
        return withConnection(datasourceId, connection -> {
            QueryResult result = executeOn(connection, sql, maxRows, properties.timeout());
            audit(datasourceId, label, sql, result);
            return result;
        });
    }

    private QueryResult withConnection(String datasourceId, SqlWork work) {
        DataSourceRecord record = datasourceRepository.findById(datasourceId)
                .orElseThrow(() -> ApiException.notFound("数据源不存在: " + datasourceId));
        guard.validate(record.type(), record.host(), record.port(), record.httpPort(), record.database());
        if (!concurrencyGate.tryAcquire()) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, ErrorCodes.QUERY_BUSY,
                    "查询并发已达上限（" + properties.concurrency() + "），请稍后再试");
        }
        try (Connection connection = open(record)) {
            return work.execute(connection);
        } catch (SQLException e) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, ErrorCodes.QUERY_FAILED, describeSqlError(e));
        } finally {
            concurrencyGate.release();
        }
    }

    private Connection open(DataSourceRecord record) throws SQLException {
        EncryptedSecret secret = datasourceRepository.findSecret(record.id())
                .orElseThrow(() -> ApiException.conflict("数据源尚未保存密码：" + record.name()));
        String password = secretCipher.decrypt(record.id(), secret);
        String url = MysqlJdbcUrls.build(record.host(), record.port(), record.database());
        Properties properties = new Properties();
        properties.setProperty("user", record.username());
        properties.setProperty("password", password == null ? "" : password);
        Connection connection = DriverManager.getConnection(url, properties);
        // 双保险之一：驱动层只读（MySQL 需 readOnlyPropagatesToServer 才下发到服务端，
        // 所以下面再显式要求只读事务）
        connection.setReadOnly(true);
        enforceReadOnlySession(connection);
        return connection;
    }

    /**
     * 显式开启只读事务（MySQL 生效；Doris 不支持则该语句失败，忽略即可）。
     *
     * <p>只读事务会让服务端拒绝该会话上的 DML——即使平台代码将来出现 bug 放行了写语句，
     * 也会在数据库侧被拦下。
     */
    private void enforceReadOnlySession(Connection connection) {
        try (Statement statement = connection.createStatement()) {
            statement.execute("SET SESSION TRANSACTION READ ONLY");
        } catch (SQLException e) {
            log.debug("会话级只读事务设置失败（Doris 等不支持时正常）：{}", e.getMessage());
        }
    }

    // ------------------------------------------------------------------ 辅助

    private void audit(String datasourceId, String table, String sql, QueryResult result) {
        // 审计只留 SQL 摘要 + 指纹：完整语句可能夹带用户数据字面量，不该整段落库
        String detail = "table=" + (table == null ? "-" : table)
                + ",rows=" + result.rowCount()
                + ",truncated=" + result.truncated()
                + ",elapsedMs=" + result.elapsedMs()
                + ",actor=" + ActorContext.current()
                + ",sqlSha256=" + sha256(sql)
                + ",sql=" + abbreviate(sql, 160);
        auditLogRepository.record("DATASOURCE_QUERY", "datasource", datasourceId, detail);
    }

    private static String describeSqlError(SQLException e) {
        StringBuilder text = new StringBuilder("查询失败：").append(nullToDash(e.getMessage()));
        if (e.getSQLState() != null) {
            text.append("（SQLState=").append(e.getSQLState());
            if (e.getErrorCode() != 0) {
                text.append(", code=").append(e.getErrorCode());
            }
            text.append('）');
        }
        return text.toString();
    }

    private static String requireTable(String table) {
        if (table == null || !TABLE_NAME.matcher(table).matches()) {
            throw ApiException.badRequest("表名不合法：" + table);
        }
        return table;
    }

    private static String resolveDirection(String direction) {
        if (direction == null || direction.isBlank()) {
            return "ASC";
        }
        String trimmed = direction.trim();
        if (!ORDER_DIRECTION.matcher(trimmed).matches()) {
            throw ApiException.badRequest("排序方向只能是 ASC 或 DESC");
        }
        return trimmed.toUpperCase(java.util.Locale.ROOT);
    }

    private static String resolveSortColumn(TableSchema schema, String orderBy, List<String> keys) {
        if (orderBy != null && !orderBy.isBlank()) {
            String candidate = orderBy.trim();
            boolean exists = schema.columns().stream()
                    .anyMatch(column -> column.name() != null && column.name().equalsIgnoreCase(candidate));
            if (!exists) {
                throw ApiException.badRequest("排序列 " + candidate + " 不在该表的列里");
            }
            return candidate;
        }
        return keys.isEmpty() ? null : keys.get(0);
    }

    /**
     * 可作为稳定分页依据的列：MySQL 报 {@code PRI}，Doris 的 UNIQUE KEY 表报 {@code UNI}。
     *
     * <p>两者都能保证"每行唯一"，用它做 ORDER BY 才能让翻页不重不漏；
     * DUP 模型的 Doris 表既没有 PRI 也没有 UNI，此时调用方必须自己指定排序列。
     */
    private static List<String> primaryKeyColumns(TableSchema schema) {
        if (schema == null || schema.columns() == null) {
            return List.of();
        }
        return schema.columns().stream()
                .filter(column -> column.name() != null && isKeyColumn(column.columnKey()))
                .map(column -> column.name())
                .toList();
    }

    private static boolean isKeyColumn(String columnKey) {
        if (columnKey == null) {
            return false;
        }
        String key = columnKey.trim().toUpperCase(java.util.Locale.ROOT);
        return key.equals("PRI") || key.equals("UNI");
    }

    /** 反引号包裹并转义：标识符已在白名单/表结构中校验过，这里只做防御性转义。 */
    private static String quote(String identifier) {
        return "`" + identifier.replace("`", "``") + "`";
    }

    private static int clamp(Integer requested, int fallback, int max) {
        int value = requested == null || requested <= 0 ? fallback : requested;
        return Math.min(value, max);
    }

    private static int estimateBytes(Object value) {
        if (value == null) {
            return 4;
        }
        if (value instanceof String text) {
            return text.length() * 2;
        }
        return 16;
    }

    private static List<String> concat(List<String> first, List<String> second) {
        List<String> merged = new ArrayList<>(first);
        merged.addAll(second);
        return merged;
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 8);
        } catch (Exception e) {
            return "-";
        }
    }

    private static String abbreviate(String value, int max) {
        String single = value.replaceAll("\\s+", " ").trim();
        return single.length() <= max ? single : single.substring(0, max) + "…";
    }

    private static String nullToDash(String value) {
        return value == null || value.isBlank() ? "-" : value;
    }

    /** 在受控连接上执行的一段逻辑。 */
    @FunctionalInterface
    private interface SqlWork {
        QueryResult execute(Connection connection);
    }
}
