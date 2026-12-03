package com.dataark.server.query;

import com.dataark.server.common.api.ApiException;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 只读 SQL 守卫（纯函数）。
 *
 * <p>这是「平台不写业务库」的<strong>第一道</strong>闸门，但**不是唯一一道**：
 * 连接层还有 {@code setReadOnly} + 只读会话事务，生产环境还要求数据源本身用只读账号（见 ADR-0042）。
 *
 * <p>为什么先做"净化"再判断，而不是直接在原文上正则匹配：
 * <ul>
 *   <li>直接匹配会把 {@code WHERE name = 'delete'} 这类正常查询判成写操作——误杀，功能就废了；</li>
 *   <li>不处理注释又会被 {@code /* x *}{@code / DELETE …} 绕过——漏杀，安全就废了。</li>
 * </ul>
 * 所以先用 {@link #sanitize} 把字符串字面量、引号标识符、注释统统替换成空白，
 * 再在**净化后的文本**上做关键字判断。两种情况都覆盖到。
 */
public final class SqlReadOnlyGuard {

    /** 单条 SQL 的长度上限：再长的语句不可能是手工写的查询，多半是粘贴事故或攻击载荷。 */
    public static final int MAX_SQL_LENGTH = 20_000;

    /** 允许的语句首关键字。写操作（DML/DDL/DCL）、事务控制、存储过程一律不在其中。 */
    private static final Set<String> ALLOWED_LEADING = Set.of(
            "SELECT", "WITH", "SHOW", "DESC", "DESCRIBE", "EXPLAIN");

    /**
     * 语句内部必须拒绝的构造。
     *
     * <p>它们都能塞进一条合法 SELECT 里，但会写文件、加锁或读服务器本地文件：
     * <ul>
     *   <li>{@code INTO OUTFILE/DUMPFILE}：往数据库服务器磁盘写文件；</li>
     *   <li>{@code FOR UPDATE} / {@code LOCK IN SHARE MODE}：拿行锁，可能阻塞线上业务；</li>
     *   <li>{@code LOAD_FILE(}：读服务器本地文件（把库当跳板读主机）；</li>
     *   <li>{@code PROCEDURE ANALYSE}：老版本 MySQL 的分析器入口。</li>
     * </ul>
     */
    private static final Pattern FORBIDDEN_INLINE = Pattern.compile(
            "\\bINTO\\s+(OUTFILE|DUMPFILE)\\b"
                    + "|\\bFOR\\s+UPDATE\\b"
                    + "|\\bLOCK\\s+IN\\s+SHARE\\s+MODE\\b"
                    + "|\\bLOAD_FILE\\s*\\("
                    + "|\\bPROCEDURE\\s+ANALYSE\\b",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    /**
     * EXPLAIN ANALYZE 会**真的执行**被解释的语句（MySQL 8.0.18+），
     * 于是 {@code EXPLAIN ANALYZE DELETE …} 等于绕过首关键字白名单。直接拒绝。
     */
    private static final Pattern EXPLAIN_ANALYZE = Pattern.compile(
            "^EXPLAIN\\s+ANALYZE\\b", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private SqlReadOnlyGuard() {
    }

    /**
     * 校验并返回可执行的 SQL 文本（去掉首尾空白与末尾分号）。
     *
     * @throws ApiException 400，消息直接面向使用者，说明为什么被拒
     */
    public static String check(String rawSql) {
        if (rawSql == null || rawSql.isBlank()) {
            throw ApiException.badRequest("SQL 不能为空");
        }
        String sql = rawSql.trim();
        if (sql.length() > MAX_SQL_LENGTH) {
            throw ApiException.badRequest(
                    "SQL 过长（" + sql.length() + " 字符，上限 " + MAX_SQL_LENGTH + "）");
        }
        // MySQL 的 /*! … */ 是**可执行**注释：把内容当代码跑。
        // 净化器无法安全地把它当注释抹掉，也不打算支持这种写法，直接拒绝。
        if (sql.contains("/*!")) {
            throw ApiException.badRequest("不支持 MySQL 可执行注释 /*! … */，请改写为普通语句");
        }

        String clean = sanitize(sql);

        String leading = firstKeyword(clean);
        if (leading == null) {
            throw ApiException.badRequest("无法识别的 SQL：没有找到语句关键字");
        }
        if (!ALLOWED_LEADING.contains(leading)) {
            throw ApiException.badRequest(
                    "只允许只读查询（SELECT / WITH / SHOW / DESC / EXPLAIN），当前语句是 " + leading
                            + "；平台不提供任何写操作");
        }
        if ("EXPLAIN".equals(leading) && EXPLAIN_ANALYZE.matcher(clean).find()) {
            throw ApiException.badRequest(
                    "不支持 EXPLAIN ANALYZE：它会真正执行被解释的语句，请去掉 ANALYZE");
        }
        if (FORBIDDEN_INLINE.matcher(clean).find()) {
            throw ApiException.badRequest(
                    "该查询包含不允许的构造（INTO OUTFILE/DUMPFILE、FOR UPDATE、"
                            + "LOCK IN SHARE MODE、LOAD_FILE、PROCEDURE ANALYSE）");
        }

        String single = stripTrailingSemicolon(sql, clean);
        return single;
    }

    /**
     * 只允许单条语句：末尾分号允许，但分号后若还有内容就是多语句。
     *
     * <p>注意用**净化后的文本**判断"分号后还有没有内容"，否则
     * {@code SELECT 1; -- 注释} 会被误判为多语句。
     */
    private static String stripTrailingSemicolon(String sql, String clean) {
        int idx = clean.indexOf(';');
        if (idx < 0) {
            return sql;
        }
        String after = clean.substring(idx + 1).trim();
        if (!after.isEmpty()) {
            throw ApiException.badRequest("只允许单条语句：检测到分号后还有内容");
        }
        // 原文里分号可能在末尾注释之前，这里按"去掉最后一个分号"处理即可
        int lastSemicolon = sql.lastIndexOf(';');
        if (lastSemicolon < 0) {
            return sql;
        }
        return sql.substring(0, lastSemicolon).trim();
    }

    /** 取净化文本里的首个关键字（跳过前导括号与空白）。 */
    static String firstKeyword(String clean) {
        String text = clean.trim();
        int i = 0;
        while (i < text.length() && (text.charAt(i) == '(' || Character.isWhitespace(text.charAt(i)))) {
            i++;
        }
        int start = i;
        while (i < text.length() && (Character.isLetter(text.charAt(i)) || text.charAt(i) == '_')) {
            i++;
        }
        if (start == i) {
            return null;
        }
        return text.substring(start, i).toUpperCase(Locale.ROOT);
    }

    /**
     * 把字符串字面量、引号标识符与注释替换为空白，保留其余字符（含换行与括号）。
     *
     * <p>支持 MySQL 的三种写法：{@code '…'}（含 {@code ''} 与 {@code \'} 转义）、
     * {@code "…"}（字符串或 ANSI 引号标识符）、{@code `…`}（标识符，仅 {@code ``} 转义），
     * 以及 {@code -- }、{@code #}、{@code /* … *}{@code /} 三种注释。
     */
    static String sanitize(String sql) {
        StringBuilder out = new StringBuilder(sql.length());
        int i = 0;
        int n = sql.length();
        while (i < n) {
            char c = sql.charAt(i);
            if (c == '\'' || c == '"' || c == '`') {
                char quote = c;
                out.append(' ');
                i++;
                while (i < n) {
                    char d = sql.charAt(i);
                    if (d == '\\' && quote != '`' && i + 1 < n) {
                        // 反斜杠转义（MySQL 默认开启，NO_BACKSLASH_ESCAPES 下退化为普通字符也不会误判）
                        out.append(' ').append(' ');
                        i += 2;
                        continue;
                    }
                    if (d == quote) {
                        if (i + 1 < n && sql.charAt(i + 1) == quote) {
                            out.append(' ').append(' '); // 连续两个引号 = 转义
                            i += 2;
                            continue;
                        }
                        out.append(' ');
                        i++;
                        break;
                    }
                    out.append(d == '\n' ? '\n' : ' ');
                    i++;
                }
                continue;
            }
            if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                while (i < n && sql.charAt(i) != '\n') {
                    out.append(' ');
                    i++;
                }
                continue;
            }
            if (c == '#') {
                while (i < n && sql.charAt(i) != '\n') {
                    out.append(' ');
                    i++;
                }
                continue;
            }
            if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                out.append(' ').append(' ');
                i += 2;
                while (i < n) {
                    if (sql.charAt(i) == '*' && i + 1 < n && sql.charAt(i + 1) == '/') {
                        out.append(' ').append(' ');
                        i += 2;
                        break;
                    }
                    out.append(sql.charAt(i) == '\n' ? '\n' : ' ');
                    i++;
                }
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }
}
