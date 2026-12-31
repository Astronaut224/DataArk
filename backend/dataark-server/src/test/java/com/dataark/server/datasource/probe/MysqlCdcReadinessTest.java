package com.dataark.server.datasource.probe;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class MysqlCdcReadinessTest {

    private static final String FULL_GRANTS =
            "GRANT SELECT, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT, RELOAD ON *.* TO `reader`@`%`";

    /** 少了 RELOAD：现场最常见的授权形态。 */
    private static final String GRANTS_WITHOUT_RELOAD =
            "GRANT SELECT, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT ON *.* TO `reader`@`%`";

    private static ServerFacts facts(List<String> grants, Map<String, String> variables) {
        return facts(grants, variables, Map.of(
                ServerFacts.MASTER_STATUS, CapabilityProbe.OK,
                ServerFacts.BINLOG_EVENTS, CapabilityProbe.OK));
    }

    private static ServerFacts facts(
            List<String> grants, Map<String, String> variables, Map<String, CapabilityProbe> capabilities) {
        return new ServerFacts("reader@%", grants, variables, capabilities, Map.of());
    }

    private static Map<String, String> goodVariables() {
        return Map.of(
                "log_bin", "ON",
                "binlog_format", "ROW",
                "binlog_row_image", "FULL",
                "binlog_row_value_options", "",
                "binlog_expire_logs_seconds", "2592000");
    }

    private static CdcReadiness evaluate(ServerFacts facts) {
        return MysqlCdcReadiness.evaluate(facts, "demo", false);
    }

    @Test
    @DisplayName("权限齐全且 binlog 合格：无阻断项、无 GRANT 语句")
    void fullyReady() {
        CdcReadiness readiness = evaluate(facts(List.of(FULL_GRANTS), goodVariables()));

        assertThat(readiness.blockers()).isEmpty();
        assertThat(readiness.privileges()).allMatch(check -> check.state() == PrivilegeCheck.GrantState.GRANTED);
        assertThat(readiness.grantStatements()).isEmpty();
        assertThat(readiness.grantScript()).isEmpty();
        assertThat(readiness.needsAttention()).isFalse();
    }

    @Test
    @DisplayName("角色授权：SHOW GRANTS 未列出但实测可用，必须判为已具备（不能给 DBA 报假警）")
    void roleGrantedPrivilegeIsResolvedByMeasurement() {
        ServerFacts facts = facts(
                List.of("GRANT SELECT, SHOW DATABASES, RELOAD ON *.* TO `reader`@`%`"),
                goodVariables());

        CdcReadiness readiness = evaluate(facts);

        assertThat(readiness.blockers()).isEmpty();
        assertThat(readiness.privileges())
                .filteredOn(check -> MysqlCdcReadiness.PRIV_REPLICATION_CLIENT.equals(check.privilege()))
                .singleElement()
                .satisfies(check -> {
                    assertThat(check.state()).isEqualTo(PrivilegeCheck.GrantState.GRANTED);
                    assertThat(check.evidence()).contains("实测可用").contains("角色授权");
                });
        assertThat(readiness.grantStatements()).isEmpty();
        assertThat(readiness.grantScript()).isEmpty();
    }

    @Test
    @DisplayName("文本有、实测被拒：以实测为准，判为缺失")
    void measuredDenialWinsOverGrantText() {
        ServerFacts facts = facts(List.of(FULL_GRANTS), goodVariables(),
                Map.of(ServerFacts.MASTER_STATUS, CapabilityProbe.DENIED,
                        ServerFacts.BINLOG_EVENTS, CapabilityProbe.DENIED));

        CdcReadiness readiness = evaluate(facts);

        assertThat(readiness.blockers()).anyMatch(text -> text.contains("REPLICATION CLIENT"));
        assertThat(readiness.grantStatements()).anyMatch(text -> text.contains("REPLICATION CLIENT"));
        assertThat(readiness.grantScript()).contains("REPLICATION CLIENT").contains("ON *.*");
    }

    @Test
    @DisplayName("缺权限时生成的完整基线带真实账号，SELECT 不再收缩到默认库")
    void grantStatementsUseRealAccountAndGlobalBaseline() {
        ServerFacts facts = new ServerFacts(
                "reader@10.0.%",
                List.of("GRANT USAGE ON *.* TO `reader`@`10.0.%`"),
                goodVariables(),
                Map.of(ServerFacts.MASTER_STATUS, CapabilityProbe.DENIED,
                        ServerFacts.BINLOG_EVENTS, CapabilityProbe.DENIED),
                Map.of());

        CdcReadiness readiness = MysqlCdcReadiness.evaluate(facts, "demo", false);

        assertThat(readiness.grantStatements()).hasSize(2);
        assertThat(readiness.grantStatements()).allSatisfy(statement ->
                assertThat(statement).startsWith("GRANT ").endsWith(";")
                        .contains("ON *.*").contains("`reader`@`10.0.%`"));
        assertThat(readiness.grantStatements()).anySatisfy(statement ->
                assertThat(statement)
                        .contains("SELECT, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT")
                        .contains("REPLICATION CLIENT")
                        .contains("REPLICATION SLAVE"));
        assertThat(readiness.grantStatements()).anySatisfy(statement ->
                assertThat(statement).contains("GRANT RELOAD ON *.*"));
        assertThat(readiness.grantStatements()).noneMatch(statement ->
                statement.contains("`demo`.*"));
        assertThat(readiness.grantScript())
                .contains("CURRENT_USER()")
                .contains("`reader`@`10.0.%`")
                .contains("SELECT, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT")
                .contains("GRANT RELOAD ON *.*");
    }

    @Test
    @DisplayName("开启「快照不加锁」：RELOAD 变为非必需、不再出现在 GRANT 语句里，并写明代价")
    void snapshotLockingNoneExemptsReload() {
        CdcReadiness readiness = MysqlCdcReadiness.evaluate(
                facts(List.of(FULL_GRANTS), goodVariables()), "demo", true);

        PrivilegeCheck reload = readiness.privileges().stream()
                .filter(check -> MysqlCdcReadiness.PRIV_RELOAD.equals(check.privilege()))
                .findFirst()
                .orElseThrow();
        assertThat(reload.required()).isFalse();
        assertThat(reload.isProblem()).isFalse();
        assertThat(readiness.grantScript()).isEmpty();
        assertThat(readiness.notes()).anyMatch(text -> text.contains("快照不加锁")).anyMatch(
                text -> text.contains("时间点一致"));
    }

    @Test
    @DisplayName("未开启不加锁且缺 RELOAD：作为必需权限报出，并提示可改用 FLUSH_TABLES")
    void reloadRequiredWhenLockingEnabled() {
        CdcReadiness readiness = evaluate(facts(List.of(GRANTS_WITHOUT_RELOAD), goodVariables()));

        PrivilegeCheck reload = readiness.privileges().stream()
                .filter(check -> MysqlCdcReadiness.PRIV_RELOAD.equals(check.privilege()))
                .findFirst()
                .orElseThrow();
        assertThat(reload.required()).isTrue();
        assertThat(reload.state()).isEqualTo(PrivilegeCheck.GrantState.MISSING);
        assertThat(readiness.grantStatements()).anyMatch(text -> text.contains("GRANT RELOAD ON *.*"));
        assertThat(readiness.grantStatements()).noneMatch(text -> text.contains("FLUSH_TABLES"));
        assertThat(readiness.grantScript())
                .contains("GRANT RELOAD ON *.*")
                .contains("GRANT FLUSH_TABLES ON *.*")
                .contains("二选一");
        assertThat(readiness.notes()).anyMatch(text -> text.contains("快照不加锁"));
    }

    @Test
    @DisplayName("动态权限 FLUSH_TABLES 可代替 RELOAD")
    void flushTablesReplacesReload() {
        CdcReadiness readiness = evaluate(facts(List.of(
                "GRANT SELECT, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT, FLUSH_TABLES ON *.* TO `reader`@`%`"),
                goodVariables()));

        assertThat(readiness.privileges())
                .filteredOn(check -> MysqlCdcReadiness.PRIV_RELOAD.equals(check.privilege()))
                .singleElement()
                .satisfies(check -> {
                    assertThat(check.state()).isEqualTo(PrivilegeCheck.GrantState.GRANTED);
                    assertThat(check.evidence()).contains("FLUSH_TABLES");
                });
        assertThat(readiness.grantScript()).isEmpty();
        assertThat(readiness.grantStatements()).isEmpty();
    }

    @Test
    @DisplayName("ALL PRIVILEGES ON *.* 视为全部具备")
    void allPrivilegesCoversEverything() {
        CdcReadiness readiness = evaluate(facts(
                List.of("GRANT ALL PRIVILEGES ON *.* TO `reader`@`%` WITH GRANT OPTION"),
                goodVariables()));

        assertThat(readiness.privileges())
                .allMatch(check -> check.state() == PrivilegeCheck.GrantState.GRANTED);
        assertThat(readiness.blockers()).isEmpty();
        assertThat(readiness.grantScript()).isEmpty();
        assertThat(readiness.grantStatements()).isEmpty();
    }

    @Test
    @DisplayName("库级 SELECT 授权也算具备（不要求全局 SELECT）")
    void databaseScopedSelectCounts() {
        CdcReadiness readiness = evaluate(facts(List.of(
                "GRANT SELECT ON `demo`.* TO `reader`@`%`",
                "GRANT SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT, RELOAD ON *.* TO `reader`@`%`"),
                goodVariables()));

        assertThat(readiness.privileges())
                .filteredOn(check -> MysqlCdcReadiness.PRIV_SELECT.equals(check.privilege()))
                .singleElement()
                .satisfies(check -> assertThat(check.state()).isEqualTo(PrivilegeCheck.GrantState.GRANTED));

        assertThat(readiness.grantStatements()).anySatisfy(statement ->
                assertThat(statement).contains("SELECT, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT")
                        .contains("ON *.*"));
        assertThat(readiness.grantStatements()).noneMatch(statement -> statement.contains("`demo`.*"));
        assertThat(readiness.notes()).anyMatch(text -> text.contains("库级授权") && text.contains("默认库"));
    }

    @Test
    @DisplayName("表级 SELECT 授权也算具备，但证据写明「仅表级授权」并提示新增表需补授权")
    void tableScopedSelectCounts() {
        CdcReadiness readiness = evaluate(facts(List.of(
                "GRANT REPLICATION SLAVE, REPLICATION CLIENT ON *.* TO `reporter`@`%`",
                "GRANT SELECT ON `demo`.`t_order_process` TO `reporter`@`%`",
                "GRANT SELECT ON `demo`.`t_order_user` TO `reporter`@`%`"),
                goodVariables()));

        // 现场 2026-12-04：逐表授权覆盖了库里所有表，旧实现一律判「缺少 SELECT」属误报
        assertThat(readiness.privileges())
                .filteredOn(check -> MysqlCdcReadiness.PRIV_SELECT.equals(check.privilege()))
                .singleElement()
                .satisfies(check -> {
                    assertThat(check.state()).isEqualTo(PrivilegeCheck.GrantState.GRANTED);
                    assertThat(check.evidence()).contains("仅表级授权").contains("2 张表");
                });

        // SHOW DATABASES 同理：MySQL 只列出有权限的库，库级/表级授权即可见
        assertThat(readiness.privileges())
                .filteredOn(check -> MysqlCdcReadiness.PRIV_SHOW_DATABASES.equals(check.privilege()))
                .singleElement()
                .satisfies(check -> assertThat(check.state())
                        .isEqualTo(PrivilegeCheck.GrantState.GRANTED));

        assertThat(readiness.notes())
                .anyMatch(text -> text.contains("表级授权") && text.contains("新增同步表"));

        // RELOAD 仍然是真的缺：它是全局权限，无法按库/表授予
        assertThat(readiness.blockers()).anyMatch(text -> text.contains("RELOAD"));
        assertThat(readiness.grantStatements()).anySatisfy(statement ->
                assertThat(statement).contains("SELECT, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT"));
        assertThat(readiness.grantStatements()).noneMatch(statement -> statement.contains("`demo`.*"));
    }

    @Test
    @DisplayName("log_bin=OFF：阻断项且明确标注必须改配置重启")
    void logBinOffBlocksAndNeedsRestart() {
        Map<String, String> variables = Map.of(
                "log_bin", "OFF",
                "binlog_format", "ROW",
                "binlog_row_image", "FULL");

        CdcReadiness readiness = evaluate(facts(List.of(FULL_GRANTS), variables));

        assertThat(readiness.blockers()).anyMatch(text -> text.contains("log_bin=OFF"));
        assertThat(readiness.binlogChecks())
                .filteredOn(check -> "log_bin".equals(check.variable()))
                .singleElement()
                .satisfies(check -> {
                    assertThat(check.severity()).isEqualTo(BinlogCheck.Severity.BLOCKER);
                    assertThat(check.needsRestart()).isTrue();
                    assertThat(check.remedy()).contains("重启");
                });
    }

    @Test
    @DisplayName("binlog_format 真的不存在：判阻断并给出升级/补丁的出路（当前连接器要求该变量）")
    void missingBinlogFormatIsBlocker() {
        Map<String, String> variables = Map.of("log_bin", "ON", "binlog_row_image", "FULL");

        CdcReadiness readiness = evaluate(facts(List.of(FULL_GRANTS), variables));

        assertThat(readiness.blockers()).anyMatch(text -> text.contains("binlog_format"));
        assertThat(readiness.binlogChecks())
                .filteredOn(check -> "binlog_format".equals(check.variable()))
                .singleElement()
                .satisfies(check -> {
                    assertThat(check.severity()).isEqualTo(BinlogCheck.Severity.BLOCKER);
                    // 出路必须写给运维：升级连接器或换源库版本，而不是只说"不支持"
                    assertThat(check.remedy()).contains("升级").contains("MySQL 版本");
                });
    }

    @Test
    @DisplayName("binlog_format=STATEMENT / row_image=MINIMAL / PARTIAL_JSON：阻断但可动态生效")
    void wrongBinlogSettingsAreBlockingButDynamic() {
        Map<String, String> variables = Map.of(
                "log_bin", "ON",
                "binlog_format", "STATEMENT",
                "binlog_row_image", "MINIMAL",
                "binlog_row_value_options", "PARTIAL_JSON");

        CdcReadiness readiness = evaluate(facts(List.of(FULL_GRANTS), variables));

        List<BinlogCheck> blockers = readiness.binlogChecks().stream()
                .filter(BinlogCheck::isBlocker)
                .toList();
        assertThat(blockers).hasSize(3);
        assertThat(blockers).allMatch(check -> !check.needsRestart());
        assertThat(blockers).allMatch(check -> check.remedy().contains("SET GLOBAL"));
    }

    @Test
    @DisplayName("binlog 保留期过短：只是建议项，不阻断")
    void shortRetentionIsOnlyWarning() {
        Map<String, String> variables = Map.of(
                "log_bin", "ON",
                "binlog_format", "ROW",
                "binlog_row_image", "FULL",
                "binlog_expire_logs_seconds", "3600");

        CdcReadiness readiness = evaluate(facts(List.of(FULL_GRANTS), variables));

        assertThat(readiness.blockers()).isEmpty();
        assertThat(readiness.warningCount()).isEqualTo(1);
        assertThat(readiness.binlogChecks())
                .filteredOn(check -> "binlog_expire_logs_seconds".equals(check.variable()))
                .singleElement()
                .satisfies(check -> assertThat(check.severity()).isEqualTo(BinlogCheck.Severity.WARNING));
    }

    @Test
    @DisplayName("binlog_do_db 不含目标库：阻断（源库根本不会为该库写 binlog）")
    void binlogDoDbExcludingTargetBlocks() {
        Map<String, String> variables = new java.util.LinkedHashMap<>(goodVariables());
        variables.put("binlog_do_db", "other_db");

        CdcReadiness readiness = evaluate(facts(List.of(FULL_GRANTS), variables));

        assertThat(readiness.blockers()).anyMatch(text -> text.contains("binlog_do_db"));
    }

    @Test
    @DisplayName("完全没有事实：全部 UNKNOWN，且不生成 GRANT 语句（不能瞎猜账号）")
    void noFactsMeansUnknown() {
        CdcReadiness readiness = MysqlCdcReadiness.evaluate(ServerFacts.empty(), "demo", false);

        assertThat(readiness.privileges())
                .allMatch(check -> check.state() == PrivilegeCheck.GrantState.UNKNOWN);
        assertThat(readiness.binlogChecks())
                .allMatch(check -> check.severity() == BinlogCheck.Severity.UNKNOWN);
        assertThat(readiness.grantStatements()).isEmpty();
        assertThat(readiness.grantScript()).isEmpty();
        assertThat(readiness.notes()).anyMatch(text ->
                text.contains("无法生成") && text.contains("GRANT 脚本"));
    }

    @Test
    @DisplayName("仅表级 SELECT 且其它必需权限齐全：单项仍判 GRANTED，但生成完整全局基线")
    void tableLevelSelectStillGeneratesFullGlobalBaseline() {
        ServerFacts facts = new ServerFacts(
                "reporter@%",
                List.of("GRANT REPLICATION SLAVE, REPLICATION CLIENT, RELOAD ON *.* TO `reporter`@`%`",
                        "GRANT SELECT ON `demo`.`t_order_process` TO `reporter`@`%`"),
                goodVariables(),
                Map.of(ServerFacts.MASTER_STATUS, CapabilityProbe.OK,
                        ServerFacts.BINLOG_EVENTS, CapabilityProbe.OK),
                Map.of());

        CdcReadiness readiness = MysqlCdcReadiness.evaluate(facts, "demo", false);

        assertThat(readiness.privileges())
                .allMatch(check -> check.state() == PrivilegeCheck.GrantState.GRANTED);
        assertThat(readiness.blockers()).isEmpty();
        assertThat(readiness.grantScript()).isNotBlank()
                .contains("SELECT, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT")
                .contains("`reporter`@`%`");
        assertThat(readiness.grantStatements()).hasSize(2);
        assertThat(readiness.grantStatements()).noneMatch(statement -> statement.contains("`demo`.*"));
        assertThat(readiness.notes()).anyMatch(text -> text.contains("表级授权"));
    }

    @Test
    @DisplayName("仅库级 SELECT 且其它必需权限齐全：生成覆盖全部库的完整基线，不输出默认库范围")
    void databaseLevelSelectStillGeneratesFullGlobalBaseline() {
        ServerFacts facts = new ServerFacts(
                "reporter@%",
                List.of("GRANT REPLICATION SLAVE, REPLICATION CLIENT, RELOAD ON *.* TO `reporter`@`%`",
                        "GRANT SELECT ON `demo`.* TO `reporter`@`%`"),
                goodVariables(),
                Map.of(ServerFacts.MASTER_STATUS, CapabilityProbe.OK,
                        ServerFacts.BINLOG_EVENTS, CapabilityProbe.OK),
                Map.of());

        CdcReadiness readiness = MysqlCdcReadiness.evaluate(facts, "demo", false);

        assertThat(readiness.privileges())
                .allMatch(check -> check.state() == PrivilegeCheck.GrantState.GRANTED);
        assertThat(readiness.blockers()).isEmpty();
        assertThat(readiness.grantScript()).contains("SELECT, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT");
        assertThat(readiness.grantStatements()).noneMatch(statement -> statement.contains("`demo`.*"));
        assertThat(readiness.notes()).anyMatch(text -> text.contains("库级授权"));
    }

    @Test
    @DisplayName("只有 binlog 阻断、全局基线已满足：不生成 GRANT 脚本")
    void binlogOnlyBlockerDoesNotGenerateGrantScript() {
        Map<String, String> variables = new java.util.LinkedHashMap<>(goodVariables());
        variables.put("log_bin", "OFF");
        ServerFacts facts = facts(List.of(FULL_GRANTS), variables);

        CdcReadiness readiness = evaluate(facts);

        assertThat(readiness.blockers()).anyMatch(text -> text.contains("log_bin=OFF"));
        assertThat(readiness.grantStatements()).isEmpty();
        assertThat(readiness.grantScript()).isEmpty();
    }

    @Test
    @DisplayName("SHOW GRANTS 不可读但 CURRENT_USER 可读：仍生成完整基线并提示 DBA 核对")
    void showGrantsUnreadableStillGeneratesFullBaseline() {
        ServerFacts facts = new ServerFacts(
                "reader@%", List.of(), goodVariables(),
                Map.of(ServerFacts.MASTER_STATUS, CapabilityProbe.OK,
                        ServerFacts.BINLOG_EVENTS, CapabilityProbe.OK),
                Map.of());

        CdcReadiness readiness = MysqlCdcReadiness.evaluate(facts, "demo", false);

        assertThat(readiness.grantScript()).isNotBlank()
                .contains("SELECT, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT")
                .contains("GRANT RELOAD ON *.*");
        assertThat(readiness.notes()).anyMatch(text -> text.contains("完整授权脚本"));
    }

    @Test
    @DisplayName("CURRENT_USER() 为空：即使缺权限也不生成脚本，并说明原因")
    void missingCurrentUserGeneratesNoScript() {
        ServerFacts facts = new ServerFacts(
                null, List.of("GRANT USAGE ON *.* TO `reader`@`%`"), goodVariables(),
                Map.of(ServerFacts.MASTER_STATUS, CapabilityProbe.DENIED,
                        ServerFacts.BINLOG_EVENTS, CapabilityProbe.DENIED),
                Map.of());

        CdcReadiness readiness = MysqlCdcReadiness.evaluate(facts, "demo", false);

        assertThat(readiness.grantScript()).isEmpty();
        assertThat(readiness.grantStatements()).isEmpty();
        assertThat(readiness.notes()).anyMatch(text -> text.contains("CURRENT_USER()"));
    }

    @Test
    @DisplayName("快照不加锁：即使生成脚本也不含 RELOAD / FLUSH_TABLES，并说明不加锁代价")
    void snapshotLockingNoneScriptExcludesReloadAndFlushTables() {
        ServerFacts facts = new ServerFacts(
                "reporter@%",
                List.of("GRANT REPLICATION SLAVE, REPLICATION CLIENT ON *.* TO `reporter`@`%`",
                        "GRANT SELECT ON `demo`.`t_order_process` TO `reporter`@`%`"),
                goodVariables(),
                Map.of(ServerFacts.MASTER_STATUS, CapabilityProbe.OK,
                        ServerFacts.BINLOG_EVENTS, CapabilityProbe.OK),
                Map.of());

        CdcReadiness readiness = MysqlCdcReadiness.evaluate(facts, "demo", true);

        assertThat(readiness.grantScript()).isNotBlank()
                .contains("SELECT, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT")
                .doesNotContain("RELOAD")
                .doesNotContain("FLUSH_TABLES");
        assertThat(readiness.grantStatements()).hasSize(1);
        assertThat(readiness.grantStatements()).noneMatch(statement ->
                statement.contains("RELOAD") || statement.contains("FLUSH_TABLES"));
        assertThat(readiness.notes()).anyMatch(text -> text.contains("快照不加锁"));
    }

    @Test
    @DisplayName("脚本确定性且不含密码 / GRANT OPTION / CREATE USER")
    void scriptIsDeterministicAndSafe() {
        ServerFacts facts = new ServerFacts(
                "reader@10.0.%",
                List.of("GRANT SELECT, SHOW DATABASES ON *.* TO `reader`@`10.0.%`"),
                goodVariables(),
                Map.of(ServerFacts.MASTER_STATUS, CapabilityProbe.DENIED,
                        ServerFacts.BINLOG_EVENTS, CapabilityProbe.DENIED),
                Map.of());

        CdcReadiness first = MysqlCdcReadiness.evaluate(facts, "demo", false);
        CdcReadiness second = MysqlCdcReadiness.evaluate(facts, "demo", false);

        assertThat(first.grantScript()).isEqualTo(second.grantScript());
        assertThat(first.grantStatements()).isEqualTo(second.grantStatements());
        assertThat(first.grantScript())
                .doesNotContain("WITH GRANT OPTION")
                .doesNotContain("CREATE USER")
                .doesNotContain("password")
                .doesNotContain("p@ss");
        assertThat(first.grantStatements()).allMatch(statement ->
                statement.startsWith("GRANT ") && !statement.startsWith("--"));
    }

    @Test
    @DisplayName("SHOW GRANTS 解析：跳过角色授权行，只认带 ON 的普通授权")
    void parseSkipsRoleGrants() {
        List<MysqlCdcReadiness.GrantLine> parsed = MysqlCdcReadiness.parseGrants(List.of(
                "GRANT `dataark_reader`@`%` TO `reader`@`%`",
                "GRANT SELECT ON `demo`.* TO `reader`@`%`",
                "GRANT USAGE ON *.* TO `reader`@`%`"));

        assertThat(parsed).hasSize(2);
        assertThat(parsed.get(0).databases()).containsExactly("demo");
    }
}
