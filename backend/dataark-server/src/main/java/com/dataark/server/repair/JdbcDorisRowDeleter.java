package com.dataark.server.repair;

import com.dataark.server.datasource.DataSourceRecord;
import com.dataark.server.datasource.MysqlJdbcUrls;
import com.dataark.server.metadata.DorisDefinitionParser;
import com.dataark.server.metadata.DorisKeyModel;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 通过 Doris 的 MySQL 协议执行按键删除（B29）。
 *
 * <p><b>为什么把值内联而不是用 `?` 占位符</b>：Doris 的 `DELETE` 对预编译参数支持不完整，
 * 传参容易在 FE 侧报语法/类型错误。这里的安全前提是**值已经被严格校验为整数**：
 * 每个键值先解析成 {@code long} 再拼回去，字符串拼接只发生在"已确认是数字"之后——
 * B20 的 KEYS 模式用的是同一套思路（字符串键直接拒绝，见 B28）。
 *
 * <p>标识符（库/表/列）同样先过白名单正则再打反引号，杜绝注入。
 */
@Component
public class JdbcDorisRowDeleter implements DorisRowDeleter {

    private static final Logger log = LoggerFactory.getLogger(JdbcDorisRowDeleter.class);

    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Pattern INTEGER = Pattern.compile("-?\\d{1,19}");

    @Override
    public int deleteByKeys(DataSourceRecord sink, String password, String table,
                            List<String> keyColumns, List<List<String>> keyValues, int chunkSize) {
        if (keyValues.isEmpty()) {
            return 0;
        }
        int size = Math.max(1, chunkSize);
        int deleted = 0;
        try (Connection connection = open(sink, password)) {
            // 先花一条 SHOW CREATE TABLE 判断「影响行数能不能当删除行数用」（B68，每次修复一次，不是每块一次）：
            //   非 MoW / 开了 mow light delete 的 Doris 表会真的删行却返回 0，实测 3.1.4。
            boolean trustAffected = affectedRowsReliable(connection, table);
            for (int from = 0; from < keyValues.size(); from += size) {
                List<List<String>> chunk = keyValues.subList(from, Math.min(from + size, keyValues.size()));
                String where = buildWhere(keyColumns, chunk);
                String sql = "DELETE FROM " + quoteTable(table) + " WHERE " + where;
                try (Statement statement = connection.createStatement()) {
                    if (trustAffected) {
                        int affected = statement.executeUpdate(sql);
                        deleted += Math.max(0, affected);
                        log.info("修复删除：{} 行（本块 {} 个键，SQL 长度 {}）",
                                affected, chunk.size(), sql.length());
                    } else {
                        // 先数再删：先数出来的就是「这批键当前真实存在的行数」，删成功即等于删除行数。
                        // 计数必须在 DELETE 之前，否则删完再数恒为 0。
                        int matched = countRows(connection, table, where);
                        int affected = statement.executeUpdate(sql);
                        deleted += matched;
                        log.info("修复删除（计数口径，本表影响行数不可信）：匹配 {} 行 / Doris 自报 {} 行"
                                        + "（本块 {} 个键）", matched, affected, chunk.size());
                    }
                }
            }
        } catch (SQLException e) {
            // 不吞异常、也不"重复尝试"：已删除的块保留事实，由调用方记录 FAILED 与已删行数
            throw new IllegalStateException("删除失败：" + e.getMessage(), e);
        }
        return deleted;
    }

    /**
     * 拼一条 DELETE。
     *
     * <p>**校验与引号都在这里做**（接受原始标识符，不接受"已经加好引号"的字符串）：
     * 让这个方法是唯一的构造入口，调用方就没有"忘了校验"的机会。
     *
     * @param table      目标表 {@code db.table}
     * @param keyColumns 键列（原始名，按白名单校验后打反引号）
     */
    static String buildDelete(String table, List<String> keyColumns, List<List<String>> chunk) {
        return "DELETE FROM " + quoteTable(table) + " WHERE " + buildWhere(keyColumns, chunk);
    }

    /**
     * 拼一条「这批键当前有多少行」的计数语句（B68）。
     *
     * <p>与 {@link #buildDelete} 共用 {@link #buildWhere}：两条语句的筛选条件必须**逐字一致**，
     * 否则"数了 3 行、删了 2 行"这种偏差根本查不出来。共用同一个构造器是唯一的保证方式。
     */
    static String buildCount(String table, List<String> keyColumns, List<List<String>> chunk) {
        return "SELECT COUNT(*) FROM " + quoteTable(table) + " WHERE " + buildWhere(keyColumns, chunk);
    }

    /**
     * 拼 WHERE 子句（DELETE 与 COUNT 共用）。
     *
     * <p>单键用 {@code IN} 列表；组合键用 {@code (a = x AND b = y) OR (...)} 展开——
     * Doris 对元组 IN 的支持因版本而异，不赌（真实 3.1.4 上两种形态都已实测，见 B68）。
     */
    static String buildWhere(List<String> keyColumns, List<List<String>> chunk) {
        if (keyColumns == null || keyColumns.isEmpty()) {
            throw new IllegalArgumentException("键列为空：没有键就无法安全删除");
        }
        if (chunk.isEmpty()) {
            throw new IllegalArgumentException("键值为空：拒绝生成无筛选条件的删除语句");
        }
        List<String> quotedKeys = new ArrayList<>();
        for (String column : keyColumns) {
            quotedKeys.add(quoteIdentifier(column, "键列"));
        }
        int keyColumnCount = quotedKeys.size();

        StringBuilder sql = new StringBuilder();
        if (keyColumnCount == 1) {
            sql.append(quotedKeys.get(0)).append(" IN (");
            for (int i = 0; i < chunk.size(); i++) {
                if (i > 0) {
                    sql.append(", ");
                }
                sql.append(literal(chunk.get(i), 0));
            }
            return sql.append(')').toString();
        }
        for (int i = 0; i < chunk.size(); i++) {
            List<String> values = chunk.get(i);
            if (values.size() != keyColumnCount) {
                throw new IllegalArgumentException("键值数量与键列不一致：" + values.size()
                        + " != " + keyColumnCount);
            }
            if (i > 0) {
                sql.append(" OR ");
            }
            sql.append('(');
            for (int j = 0; j < keyColumnCount; j++) {
                if (j > 0) {
                    sql.append(" AND ");
                }
                sql.append(quotedKeys.get(j)).append(" = ").append(literal(values, j));
            }
            sql.append(')');
        }
        return sql.toString();
    }

    /**
     * 从目标表 DDL 判断「DELETE 的影响行数能否当删除行数用」（B68，纯函数，便于单测）。
     *
     * <p>解析不到表模型（视图/老版本/非 OLAP）一律返回 {@code false}：宁可多查一次计数，
     * 也不要往审计里写一个可能是 0 的假行数。
     */
    static boolean affectedRowsReliable(String ddl) {
        return DorisDefinitionParser.parse(ddl)
                .map(DorisKeyModel::deleteAffectedRowsReliable)
                .orElse(false);
    }

    /** 只接受整数：解析成功再 toString，等于把值"重新生成"一遍而非原样拼接。 */
    private static String literal(List<String> values, int index) {
        if (index >= values.size()) {
            throw new IllegalArgumentException("缺少键值：index=" + index);
        }
        String raw = values.get(index);
        if (raw == null || !INTEGER.matcher(raw.trim()).matches()) {
            throw new IllegalArgumentException(
                    "键值不是整数，拒绝删除（非整数主键的删除需要单独的字面量转义规则，见 B28）："
                            + (raw == null ? "null" : "长度 " + raw.length() + " 的非整数"));
        }
        return Long.toString(Long.parseLong(raw.trim()));
    }

    private static String quoteTable(String table) {
        if (table == null || table.isBlank()) {
            throw new IllegalArgumentException("目标表为空");
        }
        String[] parts = table.split("\\.");
        if (parts.length != 2) {
            throw new IllegalArgumentException("目标表必须是 db.table 形式：" + table);
        }
        return quoteIdentifier(parts[0], "库名") + "." + quoteIdentifier(parts[1], "表名");
    }

    private static String quoteIdentifier(String value, String label) {
        if (value == null || !IDENTIFIER.matcher(value).matches()) {
            throw new IllegalArgumentException(label + "不是合法标识符：" + value);
        }
        return "`" + value + "`";
    }

    /**
     * 读目标表 DDL 判断影响行数是否可信（B68）。
     *
     * <p>读不到就按不可信处理（走计数口径）：DDL 读取失败不该让修复失败，也不该让它写出假行数。
     */
    private static boolean affectedRowsReliable(Connection connection, String table) {
        String sql = "SHOW CREATE TABLE " + quoteTable(table);
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(sql)) {
            if (rows.next()) {
                String ddl = rows.getString(2);
                boolean reliable = affectedRowsReliable(ddl);
                log.info("目标表 {} 删除统计口径：{}", table,
                        reliable ? "用 Doris 影响行数" : "用删除前计数（该表影响行数不可信）");
                return reliable;
            }
            log.warn("目标表 {} 的 SHOW CREATE TABLE 没有返回行，改用计数口径", table);
        } catch (SQLException e) {
            log.warn("读取目标表 {} 的 DDL 失败（{}），删除行数改用计数口径", table, e.getMessage());
        }
        return false;
    }

    /** 数「这批键当前有多少行」：必须在 DELETE 之前调用，删完再数恒为 0。 */
    private static int countRows(Connection connection, String table, String where) throws SQLException {
        String sql = "SELECT COUNT(*) FROM " + quoteTable(table) + " WHERE " + where;
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(sql)) {
            return rows.next() ? rows.getInt(1) : 0;
        }
    }

    private static Connection open(DataSourceRecord datasource, String password) throws SQLException {
        String url = MysqlJdbcUrls.build(datasource.host(), datasource.port(), datasource.database());
        Properties properties = new Properties();
        properties.setProperty("user", datasource.username());
        properties.setProperty("password", password == null ? "" : password);
        // 删除连接不需要游标，给一个中等超时，避免挂死请求线程
        properties.setProperty("connectTimeout", "5000");
        properties.setProperty("socketTimeout", "30000");
        return DriverManager.getConnection(url, properties);
    }
}
