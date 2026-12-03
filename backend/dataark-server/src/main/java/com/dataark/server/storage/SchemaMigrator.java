package com.dataark.server.storage;

import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.io.support.ResourcePatternResolver;
import org.springframework.stereotype.Component;

/**
 * 最小数据库迁移器：按版本顺序执行 classpath 下的 {@code db/migration/V*__*.sql}。
 *
 * <p>为什么不使用 Flyway：Flyway 11.7（Boot 3.5 管理版本）的社区版核心包不包含 SQLite 支持
 * （已核对 jar 内容，0 个 SQLite 类），引入 Teams 能力或额外数据库模块都不可行。
 * 本项目单节点 SQLite 的 schema 规模很小，采用“版本 + 校验和 + 事务”的自研迁移器即可满足
 * 可重复、可审计、失败即停的要求。迁移到 PostgreSQL 时应改回 Flyway（见 ADR-0004）。
 *
 * <p>行为约定：
 * <ul>
 *   <li>每个文件在独立事务中执行，失败回滚且不写入历史；</li>
 *   <li>已执行文件的校验和变化时启动失败（禁止偷偷改动历史脚本）；</li>
 *   <li>发现未记录的低版本脚本（乱序补丁）时启动失败，避免生产环境状态分叉。</li>
 * </ul>
 */
@Component
public class SchemaMigrator {

    private static final Logger log = LoggerFactory.getLogger(SchemaMigrator.class);
    private static final String MIGRATION_LOCATION = "classpath*:db/migration/V*.sql";

    private final DataSource dataSource;
    private final ResourcePatternResolver resourceResolver = new PathMatchingResourcePatternResolver();

    public SchemaMigrator(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @PostConstruct
    public void migrate() {
        try {
            doMigrate();
        } catch (IOException e) {
            throw new IllegalStateException("读取数据库迁移脚本失败: " + e.getMessage(), e);
        } catch (SQLException e) {
            throw new IllegalStateException("执行数据库迁移失败: " + e.getMessage(), e);
        }
    }

    private void doMigrate() throws IOException, SQLException {
        List<MigrationScript> scripts = discoverScripts();
        try (Connection connection = dataSource.getConnection()) {
            try (Statement statement = connection.createStatement()) {
                statement.execute("PRAGMA journal_mode = WAL");
                statement.execute("PRAGMA busy_timeout = 5000");
            }
            ensureHistoryTable(connection);
            Map<String, String> applied = loadAppliedVersions(connection);
            applyPending(connection, scripts, applied);
        }
    }

    private void ensureHistoryTable(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS sync_schema_history (
                        version     TEXT PRIMARY KEY,
                        description TEXT NOT NULL,
                        checksum    TEXT NOT NULL,
                        applied_at  TEXT NOT NULL
                    )
                    """);
        }
    }

    private Map<String, String> loadAppliedVersions(Connection connection) throws SQLException {
        Map<String, String> applied = new LinkedHashMap<>();
        try (Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(
                        "SELECT version, checksum FROM sync_schema_history ORDER BY version")) {
            while (rs.next()) {
                applied.put(rs.getString("version"), rs.getString("checksum"));
            }
        }
        return applied;
    }

    private void applyPending(Connection connection, List<MigrationScript> scripts, Map<String, String> applied)
            throws SQLException {
        String maxApplied = applied.keySet().stream().max(Comparator.naturalOrder()).orElse(null);

        for (MigrationScript script : scripts) {
            String recordedChecksum = applied.get(script.version());
            if (recordedChecksum != null) {
                if (!recordedChecksum.equals(script.checksum())) {
                    throw new IllegalStateException(
                            "迁移脚本校验和不匹配，禁止修改已执行脚本: V" + script.version() + "__"
                                    + script.description() + ".sql");
                }
                continue;
            }
            if (maxApplied != null && script.version().compareTo(maxApplied) < 0) {
                throw new IllegalStateException(
                        "检测到乱序迁移脚本 V" + script.version() + "__" + script.description()
                                + ".sql（已存在更高版本 " + maxApplied + "），请新增更高版本脚本");
            }

            applyOne(connection, script);
            log.info("已应用数据库迁移 V{}__{}", script.version(), script.description());
        }
    }

    private void applyOne(Connection connection, MigrationScript script) throws SQLException {
        boolean originalAutoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        try {
            try (Statement statement = connection.createStatement()) {
                for (String sql : splitStatements(script.content())) {
                    statement.execute(sql);
                }
            }
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO sync_schema_history (version, description, checksum, applied_at) VALUES (?, ?, ?, ?)")) {
                insert.setString(1, script.version());
                insert.setString(2, script.description());
                insert.setString(3, script.checksum());
                insert.setString(4, Instant.now().toString());
                insert.executeUpdate();
            }
            connection.commit();
        } catch (SQLException | RuntimeException e) {
            connection.rollback();
            throw new IllegalStateException(
                    "数据库迁移 V" + script.version() + "__" + script.description() + " 执行失败，已回滚", e);
        } finally {
            connection.setAutoCommit(originalAutoCommit);
        }
    }

    private List<MigrationScript> discoverScripts() throws IOException {
        Resource[] resources = resourceResolver.getResources(MIGRATION_LOCATION);
        List<MigrationScript> scripts = new ArrayList<>();
        for (Resource resource : resources) {
            String filename = resource.getFilename();
            if (filename == null) {
                continue;
            }
            MigrationScript script = parseScript(filename, resource.getContentAsByteArray());
            scripts.add(script);
        }
        scripts.sort(Comparator.comparing(MigrationScript::version));
        return scripts;
    }

    static MigrationScript parseScript(String filename, byte[] content) {
        // 形如 V001__datasource.sql
        String base = filename.substring(0, filename.length() - ".sql".length());
        int separator = base.indexOf("__");
        if (!base.startsWith("V") || separator < 0) {
            throw new IllegalStateException("迁移脚本命名不合法（应为 V<版本>__<描述>.sql）: " + filename);
        }
        String version = base.substring(1, separator);
        String description = base.substring(separator + 2);
        if (version.isBlank() || description.isBlank()) {
            throw new IllegalStateException("迁移脚本命名不合法（版本/描述不能为空）: " + filename);
        }
        if (!version.matches("\\d{3,}")) {
            throw new IllegalStateException("迁移版本必须是至少 3 位数字: " + filename);
        }
        return new MigrationScript(version, description, sha256(content), new String(content, StandardCharsets.UTF_8));
    }

    static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 不支持 SHA-256", e);
        }
    }

    /**
     * 按分号拆分语句，忽略字符串字面量、{@code --} 行注释中的分号，
     * 并把 {@code BEGIN ... END} 块（如 CREATE TRIGGER 触发器体）视为单条语句。
     *
     * <p>为什么需要块感知：V002 用 {@code CREATE TRIGGER ... BEGIN ... END;} 在数据库层
     * 守护“任务版本不可变”，朴素按分号拆分会把触发器体截断成多条非法语句
     * （SQLite 报 {@code incomplete input}）。这里用一个一层的 BEGIN/END 深度计数解决，
     * 迁移脚本不包含嵌套 BEGIN，因此无需完整 SQL 解析器。
     */
    static List<String> splitStatements(String script) {
        List<String> statements = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        StringBuilder token = new StringBuilder();
        boolean inSingleQuote = false;
        boolean inDoubleQuote = false;
        boolean inLineComment = false;
        int blockDepth = 0;

        for (int i = 0; i < script.length(); i++) {
            char ch = script.charAt(i);
            if (inLineComment) {
                if (ch == '\n') {
                    inLineComment = false;
                    current.append('\n');
                }
                continue;
            }
            if (!inSingleQuote && !inDoubleQuote && ch == '-' && i + 1 < script.length()
                    && script.charAt(i + 1) == '-') {
                inLineComment = true;
                token.setLength(0);
                i++;
                continue;
            }
            if (!inDoubleQuote && ch == '\'') {
                blockDepth = flushKeyword(token, blockDepth);
                inSingleQuote = !inSingleQuote;
                current.append(ch);
                continue;
            }
            if (!inSingleQuote && ch == '"') {
                blockDepth = flushKeyword(token, blockDepth);
                inDoubleQuote = !inDoubleQuote;
                current.append(ch);
                continue;
            }
            if (inSingleQuote || inDoubleQuote) {
                current.append(ch);
                continue;
            }
            if (Character.isLetter(ch) || ch == '_') {
                token.append(ch);
                current.append(ch);
                continue;
            }
            blockDepth = flushKeyword(token, blockDepth);
            if (ch == ';' && blockDepth == 0) {
                addIfNotBlank(statements, current);
                current.setLength(0);
                continue;
            }
            current.append(ch);
        }
        addIfNotBlank(statements, current);
        return statements;
    }

    /**
     * 遇到 {@code BEGIN} 进入块、{@code END} 退出块；返回新的深度。
     * 关键字识别不区分大小写，且只认完整标识符（避免把 {@code reopen} 当关键字）。
     */
    private static int flushKeyword(StringBuilder token, int blockDepth) {
        if (token.isEmpty()) {
            return blockDepth;
        }
        String word = token.toString();
        token.setLength(0);
        if (word.equalsIgnoreCase("BEGIN")) {
            return blockDepth + 1;
        }
        if (word.equalsIgnoreCase("END")) {
            return Math.max(0, blockDepth - 1);
        }
        return blockDepth;
    }

    private static void addIfNotBlank(List<String> statements, StringBuilder current) {
        String sql = current.toString().trim();
        if (!sql.isEmpty()) {
            statements.add(sql);
        }
    }

    record MigrationScript(String version, String description, String checksum, String content) {
    }
}
