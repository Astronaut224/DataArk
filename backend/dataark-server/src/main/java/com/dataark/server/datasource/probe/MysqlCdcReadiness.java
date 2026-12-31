package com.dataark.server.datasource.probe;

import com.dataark.server.datasource.probe.PrivilegeCheck.GrantState;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * MySQL 源库「能不能跑 CDC」的预检判定（纯函数，不连库）。
 *
 * <p>判定口径（与现场 DBA 的实际卡点对齐）：
 * <ol>
 *   <li><b>REPLICATION CLIENT</b>：读 binlog 位点（{@code SHOW MASTER STATUS}）。缺了作业起不来，
 *       这也是 2026-12-03 现场作业无限 RESTARTING 的根因；</li>
 *   <li><b>REPLICATION SLAVE</b>：读 binlog 内容（{@code SHOW BINLOG EVENTS}）；</li>
 *   <li><b>SELECT / SHOW DATABASES</b>：快照读与元数据浏览；</li>
 *   <li><b>RELOAD</b>（或动态权限 {@code FLUSH_TABLES}）：{@code FLUSH TABLES WITH READ LOCK}
 *       需要它——**仅在快照加锁时**。开启「快照不加锁」后本项不再要求。</li>
 * </ol>
 *
 * <p>两条刻意的安全/准确性约束：
 * <ul>
 *   <li><b>绝不实测 {@code FLUSH TABLES WITH READ LOCK}</b>：那会真的锁住生产源库并阻塞写入。
 *       测连接不能对业务库动手，RELOAD 只能依据授权文本判断；</li>
 *   <li><b>实测优先于授权文本</b>：{@code SHOW GRANTS} 不展开角色授权，
 *       只看文本会把「通过角色拿到权限」误判成缺权限（详见 {@link CapabilityProbe}）。</li>
 * </ul>
 */
public final class MysqlCdcReadiness {

    public static final String PRIV_SELECT = "SELECT";
    public static final String PRIV_SHOW_DATABASES = "SHOW DATABASES";
    public static final String PRIV_REPLICATION_CLIENT = "REPLICATION CLIENT";
    public static final String PRIV_REPLICATION_SLAVE = "REPLICATION SLAVE";
    public static final String PRIV_RELOAD = "RELOAD";
    public static final String PRIV_FLUSH_TABLES = "FLUSH_TABLES";

    /** binlog 保留期低于该值给出建议（秒）：大表快照可能跑很久，位点不能被清掉。 */
    private static final long MIN_BINLOG_RETENTION_SECONDS = 86_400L;

    private MysqlCdcReadiness() {
    }

    /**
     * @param facts             JDBC 探测顺带取回的事实；没有数据时所有结论为 UNKNOWN（不默认通过）
     * @param database          数据源默认库，可为空
     * @param snapshotLockingNone 是否启用「快照不加锁」（免 RELOAD）
     */
    public static CdcReadiness evaluate(ServerFacts facts, String database, boolean snapshotLockingNone) {
        ServerFacts safeFacts = facts == null ? ServerFacts.empty() : facts;
        List<GrantLine> grantLines = parseGrants(safeFacts.grants());
        boolean grantsReadable = !safeFacts.grants().isEmpty();
        String db = database == null || database.isBlank() ? null : database.trim();

        List<PrivilegeCheck> privileges = List.of(
                resolveGlobal(safeFacts, grantsReadable, grantLines,
                        PRIV_REPLICATION_CLIENT, "读取 binlog 位点（SHOW MASTER STATUS），缺了 CDC 作业起不来",
                        ServerFacts.MASTER_STATUS),
                resolveGlobal(safeFacts, grantsReadable, grantLines,
                        PRIV_REPLICATION_SLAVE, "读取 binlog 内容（SHOW BINLOG EVENTS / 以从库身份拉流）",
                        ServerFacts.BINLOG_EVENTS),
                resolveDatabaseScoped(safeFacts, grantsReadable, grantLines, db,
                        PRIV_SELECT, "快照读与补数读取业务表数据"),
                // 列出库：MySQL 的 SHOW DATABASES 不是"逐条授予"的权限，而是"有任意权限即可见对应库"，
                // 且全局权限对所有库可见。旧实现按"必须有 SHOW DATABASES 授权行"判定，
                // 逐表授权的账号必然误报（现场 2026-12-04）。
                resolveShowDatabases(grantsReadable, grantLines, db),
                resolveReload(grantsReadable, grantLines, snapshotLockingNone));

        List<BinlogCheck> binlogChecks = binlogChecks(safeFacts, db);

        List<String> blockers = new ArrayList<>();
        for (PrivilegeCheck privilege : privileges) {
            if (privilege.isProblem()) {
                blockers.add("账号缺少 " + privilege.privilege() + "：" + privilege.purpose());
            }
        }
        for (BinlogCheck check : binlogChecks) {
            if (check.isBlocker()) {
                blockers.add(check.variable() + "=" + display(check.actual()) + "，要求 "
                        + check.expected() + "：" + check.remedy());
            }
        }

        List<String> notes = new ArrayList<>();
        if (snapshotLockingNone) {
            notes.add("已启用「快照不加锁」（debezium.snapshot.locking.mode=none）："
                    + "不再需要 RELOAD / FLUSH_TABLES 权限。代价是初始快照不保证时间点一致（见 ADR）。");
        } else if (privileges.stream().anyMatch(check ->
                PRIV_RELOAD.equals(check.privilege()) && check.state() != PrivilegeCheck.GrantState.GRANTED)) {
            notes.add("DBA 不肯给 RELOAD 时，可在此数据源上开启「快照不加锁」，"
                    + "gen 出的 YAML 会带 debezium.snapshot.locking.mode: none。");
        }
        if (binlogChecks.stream().anyMatch(check -> check.severity() == BinlogCheck.Severity.WARNING)) {
            notes.add("binlog 预检有非阻断建议项，详见上方表格。");
        }
        // 表级/库级授权能让当前默认库跑起来，但不覆盖其它库/新增表——提示使用完整全局基线脚本
        if (db != null && privileges.stream().anyMatch(check ->
                PRIV_SELECT.equals(check.privilege())
                        && check.state() == PrivilegeCheck.GrantState.GRANTED)
                && hasOnlyTableLevel(grantLines, PRIV_SELECT, db)) {
            notes.add("SELECT 当前为表级授权：只覆盖授权时列出的表；新增同步表或其它库前，"
                    + "请执行完整授权 SQL（全局 SELECT 覆盖该 MySQL 所有库）。");
        } else if (db != null && privileges.stream().anyMatch(check ->
                PRIV_SELECT.equals(check.privilege())
                        && check.state() == PrivilegeCheck.GrantState.GRANTED)
                && hasDatabaseLevel(grantLines, PRIV_SELECT, db)) {
            notes.add("SELECT 当前为库级授权（仅 `" + db + "`.*）：只覆盖默认库；"
                    + "如需其它库，请执行完整授权 SQL（全局 SELECT 覆盖该 MySQL 所有库）。");
        }

        String currentUser = safeFacts.currentUser();
        boolean globalSelect = hasGlobal(grantLines, PRIV_SELECT);
        boolean requiredProblem = privileges.stream().anyMatch(check -> check.required()
                && (check.state() == PrivilegeCheck.GrantState.MISSING
                || check.state() == PrivilegeCheck.GrantState.UNKNOWN));
        GrantPlan grant = currentUser == null || currentUser.isBlank()
                || (!requiredProblem && globalSelect)
                ? GrantPlan.empty()
                : buildGrantPlan(currentUser, snapshotLockingNone);

        if (currentUser == null || currentUser.isBlank()) {
            notes.add("未读到当前账号（CURRENT_USER() 为空），无法生成账号级 GRANT 脚本；"
                    + "请按实际账号手工补权限。");
        } else if (!grantsReadable) {
            notes.add("未能读取现有授权（SHOW GRANTS 不可读或仅通过角色获得权限）："
                    + "已按全局基线生成完整授权脚本，请 DBA 核对后执行。");
        }

        return new CdcReadiness(privileges, binlogChecks, grant.statements(), grant.script(),
                blockers, notes);
    }

    // ------------------------------------------------------------------ 权限

    private static PrivilegeCheck resolveGlobal(
            ServerFacts facts,
            boolean grantsReadable,
            List<GrantLine> grants,
            String privilege,
            String purpose,
            String capabilityKey) {
        boolean textGranted = hasGlobal(grants, privilege);
        CapabilityProbe measured = facts.capability(capabilityKey);
        return resolve(privilege, textGranted, measured, true, purpose, grantsReadable,
                facts.capabilityNotes().get(capabilityKey));
    }

    /**
     * 「列出库」的判定：不要求授权里出现 SHOW DATABASES 这一行。
     *
     * <p>MySQL 语义：{@code SHOW DATABASES} 列出的是**当前账号有权限的库**；有全局权限则全部可见。
     * 所以只要满足其一即视为可用：① 存在任意全局授权；② 存在覆盖该库的库级/表级授权。
     *
     * <p>若界面仍看不到库列表，请使用完整授权脚本（显式包含全局 {@code SHOW DATABASES}）。
     */
    private static PrivilegeCheck resolveShowDatabases(
            boolean grantsReadable, List<GrantLine> grants, String database) {
        boolean globalAny = grants.stream().anyMatch(GrantLine::global);
        boolean scopeAny = database != null && grants.stream()
                .anyMatch(line -> line.databases().contains(database));
        boolean granted = globalAny || scopeAny;
        String purpose = "元数据浏览（列出库）：MySQL 只列出有权限的库；完整授权脚本会显式授予全局 SHOW DATABASES";
        String evidence;
        if (!grantsReadable) {
            evidence = "未读到授权信息，无法判定";
        } else if (globalAny) {
            evidence = "依据：存在全局授权（ON *.*），所有库可见";
        } else if (scopeAny) {
            evidence = "依据：存在覆盖该库的库级/表级授权（MySQL 只列出有权限的库）；完整脚本可覆盖全部库";
        } else {
            evidence = "SHOW GRANTS 未列出任何全局或覆盖该库的授权";
        }
        return new PrivilegeCheck(PRIV_SHOW_DATABASES, stateOf(granted, grantsReadable),
                true, purpose, evidence);
    }

    private static PrivilegeCheck resolveDatabaseScoped(
            ServerFacts facts,
            boolean grantsReadable,
            List<GrantLine> grants,
            String database,
            String privilege,
            String purpose) {
        boolean textGranted = hasGlobal(grants, privilege)
                || (database != null && grants.stream().anyMatch(line ->
                        line.covers(privilege) && line.databases().contains(database)));
        // SELECT 没有安全的实测方法（不知道要读哪张表），只能依赖授权文本
        PrivilegeCheck check = resolve(privilege, textGranted, CapabilityProbe.UNKNOWN, true,
                purpose, grantsReadable, null);
        if (check.state() == PrivilegeCheck.GrantState.GRANTED) {
            String scope = describeScope(grants, privilege, database);
            if (scope != null) {
                // 证据要写明授权范围：表级授权能跑现有表，但新增表会缺权限
                return new PrivilegeCheck(privilege, check.state(), check.required(), purpose,
                        "SHOW GRANTS 已列出（" + scope + "）");
            }
        }
        return check;
    }

    private static PrivilegeCheck resolveReload(
            boolean grantsReadable, List<GrantLine> grants, boolean snapshotLockingNone) {
        boolean granted = hasGlobal(grants, PRIV_RELOAD) || hasGlobal(grants, PRIV_FLUSH_TABLES);
        boolean required = !snapshotLockingNone;
        String purpose = required
                ? "初始快照的全局读锁（FLUSH TABLES WITH READ LOCK）；可用动态权限 FLUSH_TABLES 代替"
                : "初始快照的全局读锁；当前已启用「快照不加锁」，不再需要";
        String evidence;
        if (granted) {
            evidence = hasGlobal(grants, PRIV_RELOAD) ? "SHOW GRANTS 已列出 RELOAD" : "SHOW GRANTS 已列出动态权限 FLUSH_TABLES";
        } else if (!grantsReadable) {
            evidence = "未读到授权信息，无法判定";
        } else {
            evidence = "SHOW GRANTS 未列出（刻意不实测：测连接不能真去锁生产库）";
        }
        return new PrivilegeCheck(PRIV_RELOAD, stateOf(granted, grantsReadable), required, purpose, evidence);
    }

    private static PrivilegeCheck resolve(
            String privilege,
            boolean textGranted,
            CapabilityProbe measured,
            boolean required,
            String purpose,
            boolean grantsReadable,
            String note) {
        GrantState state;
        String evidence;
        if (measured == CapabilityProbe.OK) {
            state = GrantState.GRANTED;
            evidence = textGranted
                    ? "实测可用（SHOW GRANTS 亦已列出）"
                    : "实测可用（SHOW GRANTS 未列出，应为角色授权）";
        } else if (measured == CapabilityProbe.DENIED) {
            state = GrantState.MISSING;
            evidence = textGranted
                    ? "SHOW GRANTS 已列出，但实测被拒" + suffix(note)
                    : "实测被拒" + suffix(note);
        } else if (grantsReadable) {
            state = textGranted ? GrantState.GRANTED : GrantState.MISSING;
            evidence = textGranted ? "SHOW GRANTS 已列出" : "SHOW GRANTS 未列出";
        } else {
            state = GrantState.UNKNOWN;
            evidence = "未读到授权信息，无法判定";
        }
        return new PrivilegeCheck(privilege, state, required, purpose, evidence);
    }

    private static GrantState stateOf(boolean granted, boolean readable) {
        if (granted) {
            return GrantState.GRANTED;
        }
        return readable ? GrantState.MISSING : GrantState.UNKNOWN;
    }

    private static String suffix(String note) {
        return note == null || note.isBlank() ? "" : "：" + note;
    }

    private static boolean hasGlobal(List<GrantLine> grants, String privilege) {
        return grants.stream().anyMatch(line -> line.global() && line.covers(privilege));
    }

    // ------------------------------------------------------------------ binlog

    private static List<BinlogCheck> binlogChecks(ServerFacts facts, String database) {
        List<BinlogCheck> checks = new ArrayList<>();
        checks.add(logBinCheck(facts));
        checks.add(binlogFormatCheck(facts));
        checks.add(binlogRowImageCheck(facts));
        checks.add(binlogRowValueOptionsCheck(facts));
        checks.add(retentionCheck(facts));
        checks.add(dbFilterCheck(facts, database));
        return checks;
    }

    private static BinlogCheck logBinCheck(ServerFacts facts) {
        String actual = facts.variable("log_bin");
        if (actual == null) {
            return unknownCheck("log_bin", "ON");
        }
        boolean on = isOn(actual);
        if (on) {
            return new BinlogCheck("log_bin", actual, "ON", BinlogCheck.Severity.OK, false, "已开启");
        }
        return new BinlogCheck("log_bin", actual, "ON", BinlogCheck.Severity.BLOCKER, true,
                "在 my.cnf/my.ini 的 [mysqld] 段加 log_bin=ON（只读系统变量，必须重启 mysqld 生效）");
    }

    private static BinlogCheck binlogFormatCheck(ServerFacts facts) {
        String actual = facts.variable("binlog_format");
        if (actual == null) {
            if (facts.variables().isEmpty()) {
                return unknownCheck("binlog_format", "ROW");
            }
            // 变量读不到 ≠ 配置错误，但当前连接器启动时会读它并要求 ROW：
            // 真没有这个变量（某些版本已移除）时，作业会在提交阶段抛
            // "configured with binlog_format  rather than ROW"（变量位置是空的）。
            // 这不是"平台不支持该版本"，而是"该版本 + 当前连接器"这个组合跑不了；
            // 出路是升级连接器，或改用仍保留该变量的源库版本。
            return new BinlogCheck("binlog_format", "(不存在)", "ROW", BinlogCheck.Severity.BLOCKER, false,
                    "该源库未暴露 binlog_format，而当前连接器要求它存在且为 ROW；"
                            + "请升级到不再读取该变量的连接器版本，或改用仍保留该变量的 MySQL 版本");
        }
        if ("ROW".equalsIgnoreCase(actual)) {
            return new BinlogCheck("binlog_format", actual, "ROW", BinlogCheck.Severity.OK, false, "已是 ROW");
        }
        return new BinlogCheck("binlog_format", actual, "ROW", BinlogCheck.Severity.BLOCKER, false,
                "执行 SET GLOBAL binlog_format='ROW'; 并在 my.cnf 固化（8.0 可动态生效，无需重启）");
    }

    private static BinlogCheck binlogRowImageCheck(ServerFacts facts) {
        String actual = facts.variable("binlog_row_image");
        if (actual == null) {
            return unknownCheck("binlog_row_image", "FULL");
        }
        if ("FULL".equalsIgnoreCase(actual)) {
            return new BinlogCheck("binlog_row_image", actual, "FULL", BinlogCheck.Severity.OK, false, "已是 FULL");
        }
        return new BinlogCheck("binlog_row_image", actual, "FULL", BinlogCheck.Severity.BLOCKER, false,
                "执行 SET GLOBAL binlog_row_image='FULL'; 并在 my.cnf 固化（动态生效，无需重启）；"
                        + "MINIMAL/NOBLOB 会让 CDC 拿不到完整行像");
    }

    private static BinlogCheck binlogRowValueOptionsCheck(ServerFacts facts) {
        String actual = facts.variable("binlog_row_value_options");
        if (actual == null || actual.isBlank()) {
            if (facts.variables().isEmpty()) {
                return unknownCheck("binlog_row_value_options", "(空)");
            }
            return new BinlogCheck("binlog_row_value_options", "", "(空)", BinlogCheck.Severity.OK, false,
                    "未启用 PARTIAL_JSON");
        }
        if (actual.toUpperCase(Locale.ROOT).contains("PARTIAL_JSON")) {
            return new BinlogCheck("binlog_row_value_options", actual, "(空)", BinlogCheck.Severity.BLOCKER, false,
                    "执行 SET GLOBAL binlog_row_value_options=''; 并在 my.cnf 固化（动态生效）；"
                            + "PARTIAL_JSON 的部分更新事件 CDC 无法解析");
        }
        return new BinlogCheck("binlog_row_value_options", actual, "(空)", BinlogCheck.Severity.OK, false, "可解析");
    }

    private static BinlogCheck retentionCheck(ServerFacts facts) {
        Long seconds = retentionSeconds(facts);
        if (seconds == null) {
            if (facts.variables().isEmpty()) {
                return unknownCheck("binlog_expire_logs_seconds", "≥ " + MIN_BINLOG_RETENTION_SECONDS);
            }
            return new BinlogCheck("binlog_expire_logs_seconds", "(未读取)", "≥ " + MIN_BINLOG_RETENTION_SECONDS,
                    BinlogCheck.Severity.OK, false, "未读取到保留期设置");
        }
        if (seconds < MIN_BINLOG_RETENTION_SECONDS) {
            return new BinlogCheck("binlog_expire_logs_seconds", seconds + " 秒", "≥ " + MIN_BINLOG_RETENTION_SECONDS + " 秒",
                    BinlogCheck.Severity.WARNING, false,
                    "保留期过短：大表首次快照期间 binlog 可能被清理，导致位点丢失；"
                            + "建议 SET GLOBAL binlog_expire_logs_seconds=259200;（3 天，动态生效）");
        }
        return new BinlogCheck("binlog_expire_logs_seconds", seconds + " 秒",
                "≥ " + MIN_BINLOG_RETENTION_SECONDS + " 秒", BinlogCheck.Severity.OK, false, "保留期足够");
    }

    private static Long retentionSeconds(ServerFacts facts) {
        Long seconds = parseLong(facts.variable("binlog_expire_logs_seconds"));
        if (seconds != null) {
            return seconds;
        }
        Long days = parseLong(facts.variable("expire_logs_days"));
        return days == null ? null : days * 86_400L;
    }

    private static BinlogCheck dbFilterCheck(ServerFacts facts, String database) {
        if (facts.variables().isEmpty()) {
            return unknownCheck("binlog_do_db / binlog_ignore_db", "(未设置)");
        }
        String doDb = facts.variable("binlog_do_db");
        String ignoreDb = facts.variable("binlog_ignore_db");
        boolean hasDo = doDb != null && !doDb.isBlank();
        boolean hasIgnore = ignoreDb != null && !ignoreDb.isBlank();
        if (!hasDo && !hasIgnore) {
            return new BinlogCheck("binlog_do_db / binlog_ignore_db", "(未设置)", "(未设置)",
                    BinlogCheck.Severity.OK, false, "未做库级 binlog 过滤");
        }
        String actual = (hasDo ? "binlog_do_db=" + doDb : "") + (hasDo && hasIgnore ? "; " : "")
                + (hasIgnore ? "binlog_ignore_db=" + ignoreDb : "");
        if (database == null) {
            return new BinlogCheck("binlog_do_db / binlog_ignore_db", actual, "(未设置)", BinlogCheck.Severity.WARNING,
                    false, "已配置库级过滤，但数据源未指定默认库，无法校验目标库是否会被过滤掉");
        }
        if (hasDo && !containsDb(doDb, database)) {
            return new BinlogCheck("binlog_do_db / binlog_ignore_db", actual, "(未设置)", BinlogCheck.Severity.BLOCKER,
                    false, "binlog_do_db 不含目标库 " + database + "：源库不会为该库写 binlog，CDC 收不到任何变更");
        }
        if (hasIgnore && containsDb(ignoreDb, database)) {
            return new BinlogCheck("binlog_do_db / binlog_ignore_db", actual, "(未设置)", BinlogCheck.Severity.BLOCKER,
                    false, "binlog_ignore_db 含目标库 " + database + "：该库的变更不会写入 binlog");
        }
        return new BinlogCheck("binlog_do_db / binlog_ignore_db", actual, "(未设置)", BinlogCheck.Severity.OK,
                false, "目标库未被过滤");
    }

    private static BinlogCheck unknownCheck(String variable, String expected) {
        return new BinlogCheck(variable, "(未读取)", expected, BinlogCheck.Severity.UNKNOWN, false,
                "未能读取该变量（账号可能被限制 SHOW VARIABLES），请 DBA 手工核对");
    }

    // ------------------------------------------------------------------ GRANT

    /**
     * 生成完整全局基线脚本：不再按“缺项增量”拼语句，也不再把 SELECT 收缩到默认库。
     *
     * <p>同一份 {@link GrantPlan} 同时给出可执行语句与带注释的整段脚本，避免两处漂移。
     * 脚本不含时间戳等不稳定内容；快照不加锁分支不出现 RELOAD/FLUSH_TABLES 字样。
     */
    private static GrantPlan buildGrantPlan(String currentUser, boolean snapshotLockingNone) {
        String account = quoteAccount(currentUser);
        List<String> statements = new ArrayList<>();
        statements.add("GRANT " + PRIV_SELECT + ", " + PRIV_SHOW_DATABASES + ", "
                + PRIV_REPLICATION_SLAVE + ", " + PRIV_REPLICATION_CLIENT
                + " ON *.* TO " + account + ";");
        if (!snapshotLockingNone) {
            statements.add("GRANT " + PRIV_RELOAD + " ON *.* TO " + account + ";");
        }

        StringBuilder script = new StringBuilder();
        script.append("-- DataArk CDC 源库账号的完整授权脚本\n");
        script.append("-- 适用账号：").append(currentUser).append("（来自 CURRENT_USER()）\n");
        script.append("-- 本脚本覆盖该 MySQL 的所有数据库（全局 SELECT / SHOW DATABASES）；")
                .append("执行后请回到数据源「测试连接」重新检测。\n");
        script.append("-- 本脚本不处理 binlog 参数（log_bin / binlog_format / binlog_row_image 等）。\n");
        script.append("-- 可重复执行；不会创建账号、不会授予 GRANT OPTION、不会修改数据。\n");
        if (snapshotLockingNone) {
            script.append("-- 当前已启用「快照不加锁」：无需全局读锁权限；")
                    .append("代价是初始快照不保证时间点一致。\n");
        } else {
            script.append("-- 当前使用默认快照加锁：包含 ").append(PRIV_RELOAD)
                    .append("。若 DBA 只愿授予动态权限，可用下一行替代 ")
                    .append(PRIV_RELOAD).append("（二选一，不要同时授予）：\n");
            script.append("-- GRANT ").append(PRIV_FLUSH_TABLES).append(" ON *.* TO ")
                    .append(account).append(";\n");
        }
        script.append('\n').append(String.join("\n", statements)).append('\n');
        return new GrantPlan(script.toString(), List.copyOf(statements));
    }

    /** {@code reader@10.0.%} → {@code `reader`@`10.0.%`}。 */
    static String quoteAccount(String currentUser) {
        int at = currentUser.lastIndexOf('@');
        if (at <= 0) {
            return quoteIdentifier(currentUser);
        }
        return quoteIdentifier(currentUser.substring(0, at)) + "@" + quoteIdentifier(currentUser.substring(at + 1));
    }

    private static String quoteIdentifier(String raw) {
        String value = Objects.requireNonNullElse(raw, "");
        return "`" + value.replace("`", "``") + "`";
    }

    // ------------------------------------------------------------------ 解析

    /**
     * 解析 {@code SHOW GRANTS} 文本。
     *
     * <p>只处理带 {@code ON} 的普通授权；角色授权行（{@code GRANT 'r'@'%' TO ...}）没有 ON，
     * 会被跳过——这正是必须配合实测的原因。
     */
    static List<GrantLine> parseGrants(List<String> grants) {
        List<GrantLine> lines = new ArrayList<>();
        if (grants == null) {
            return lines;
        }
        for (String raw : grants) {
            if (raw == null) {
                continue;
            }
            String line = raw.trim();
            String upper = line.toUpperCase(Locale.ROOT);
            if (!upper.startsWith("GRANT ")) {
                continue;
            }
            int on = upper.indexOf(" ON ");
            int to = upper.indexOf(" TO ");
            if (on < 0 || to < 0 || to < on) {
                continue;
            }
            String privilegePart = line.substring("GRANT ".length(), on).trim();
            String scope = line.substring(on + " ON ".length(), to).trim();
            Scope parsed = parseScope(scope);
            Set<String> privileges = new LinkedHashSet<>();
            boolean all = false;
            for (String item : privilegePart.split(",")) {
                String privilege = normalizePrivilege(item);
                if (privilege.isEmpty()) {
                    continue;
                }
                if ("ALL PRIVILEGES".equals(privilege) || "ALL".equals(privilege)) {
                    all = true;
                } else {
                    privileges.add(privilege);
                }
            }
            lines.add(new GrantLine(privileges, all, parsed.global(), parsed.databases(), parsed.tables()));
        }
        return lines;
    }

    private static String normalizePrivilege(String raw) {
        // 只去反引号与多余空白：动态权限名本身带下划线（FLUSH_TABLES），不能替换成空格
        return raw.replace("`", " ").trim().replaceAll("\\s+", " ").toUpperCase(Locale.ROOT);
    }

    private static Scope parseScope(String scope) {
        String cleaned = scope.replace("`", "").trim();
        if ("*.*".equals(cleaned)) {
            return new Scope(true, Set.of(), Set.of());
        }
        if (cleaned.endsWith(".*")) {
            String db = cleaned.substring(0, cleaned.length() - 2).trim();
            return new Scope(false, db.isEmpty() ? Set.of() : Set.of(db), Set.of());
        }
        // db.table：表级授权。对该库而言是**有效授权**（这些表能读），只是不覆盖整库——
        // 现场 2026-12-04：账号逐表授权了 hg_data 全部 8 张 + hg_system 4 张，
        // 旧实现把表级授权一律判为"不算整库"，于是误报「缺少 SELECT」，而实际查询完全正常。
        int dot = cleaned.indexOf('.');
        if (dot > 0 && dot < cleaned.length() - 1) {
            String db = cleaned.substring(0, dot).trim();
            String table = cleaned.substring(dot + 1).trim();
            if (!db.isEmpty() && !"*".equals(db) && !table.isEmpty() && !"*".equals(table)) {
                return new Scope(false, Set.of(db), Set.of(db + "." + table));
            }
        }
        return new Scope(false, Set.of(), Set.of());
    }

    /**
     * 授权范围描述：全局 / 库级 / 仅表级（N 张表）。
     *
     * <p>为什么要区分：表级授权能让现有表跑起来，但**新增表就会缺权限**，
     * 这跟"整库授权"不是同一件事，必须在证据里说清楚，不能笼统写"已列出"。
     */
    /**
     * 该库的此权限是否**只有表级授权**（没有全局、没有库级）。
     *
     * <p>用于给"新增表会缺权限"的提示；有库级/全局授权时不该提示。
     */
    private static boolean hasOnlyTableLevel(List<GrantLine> grants, String privilege, String database) {
        if (hasGlobal(grants, privilege)) {
            return false;
        }
        boolean hasTable = false;
        for (GrantLine line : grants) {
            if (!line.covers(privilege) || !line.databases().contains(database)) {
                continue;
            }
            if (line.tables().isEmpty()) {
                return false; // 库级授权
            }
            hasTable = true;
        }
        return hasTable;
    }

    /** 该库的此权限是否有库级授权（全局不算；表级与库级并存时仍算库级）。 */
    private static boolean hasDatabaseLevel(List<GrantLine> grants, String privilege, String database) {
        if (hasGlobal(grants, privilege)) {
            return false;
        }
        return grants.stream().anyMatch(line -> line.covers(privilege)
                && line.databases().contains(database)
                && line.tables().isEmpty());
    }

    private static String describeScope(List<GrantLine> grants, String privilege, String database) {
        if (hasGlobal(grants, privilege)) {
            return "全局授权 ON *.*";
        }
        if (database == null) {
            return null;
        }
        boolean databaseLevel = false;
        Set<String> tables = new LinkedHashSet<>();
        for (GrantLine line : grants) {
            if (!line.covers(privilege) || !line.databases().contains(database)) {
                continue;
            }
            if (line.tables().isEmpty()) {
                databaseLevel = true;
            } else {
                tables.addAll(line.tables());
            }
        }
        if (databaseLevel) {
            return "库级授权 ON " + database + ".*";
        }
        if (!tables.isEmpty()) {
            return "仅表级授权（" + tables.size() + " 张表；新增表需补授权）";
        }
        return null;
    }

    private static boolean containsDb(String list, String database) {
        for (String item : list.split(",")) {
            if (item.trim().equalsIgnoreCase(database)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isOn(String value) {
        String normalized = value.trim().toUpperCase(Locale.ROOT);
        return "ON".equals(normalized) || "1".equals(normalized) || "TRUE".equals(normalized);
    }

    private static Long parseLong(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String display(String value) {
        return value == null || value.isBlank() ? "(未设置)" : value;
    }

    /** 一条 {@code SHOW GRANTS} 解析结果。 */
    record GrantLine(Set<String> privileges, boolean all, boolean global, Set<String> databases,
                     Set<String> tables) {

        boolean covers(String privilege) {
            return all || privileges.contains(privilege);
        }
    }

    private record Scope(boolean global, Set<String> databases, Set<String> tables) {
    }

    /** 一次完整基线生成的结果：script 与 statements 同源。 */
    private record GrantPlan(String script, List<String> statements) {

        static GrantPlan empty() {
            return new GrantPlan("", List.of());
        }
    }
}
