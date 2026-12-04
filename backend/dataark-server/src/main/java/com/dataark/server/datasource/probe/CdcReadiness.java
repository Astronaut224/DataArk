package com.dataark.server.datasource.probe;

import java.util.List;

/**
 * MySQL 源库的 CDC 就绪报告（权限 + binlog 配置）。
 *
 * <p>为什么单独成型而不是塞进 {@link ProbeStep#detail()} 的一句话：
 * 界面要逐条展示「缺哪个权限、为什么需要、该执行哪条 GRANT」，还要标出
 * 「改完要重启」和「改完动态生效」的区别。文本拼接做不到可复制、可逐行渲染。
 *
 * @param privileges     每条权限的判定
 * @param binlogChecks   每条 binlog 配置的判定
 * @param grantStatements 可直接复制执行的 GRANT 语句（按缺失项生成，已给全就不生成）
 * @param blockers       阻断项的可读描述（缺必需权限、binlog 阻塞项）
 * @param notes          非阻断但有价值的说明（如「快照不加锁，RELOAD 已不再要求」）
 */
public record CdcReadiness(
        List<PrivilegeCheck> privileges,
        List<BinlogCheck> binlogChecks,
        List<String> grantStatements,
        List<String> blockers,
        List<String> notes) {

    public CdcReadiness {
        privileges = privileges == null ? List.of() : List.copyOf(privileges);
        binlogChecks = binlogChecks == null ? List.of() : List.copyOf(binlogChecks);
        grantStatements = grantStatements == null ? List.of() : List.copyOf(grantStatements);
        blockers = blockers == null ? List.of() : List.copyOf(blockers);
        notes = notes == null ? List.of() : List.copyOf(notes);
    }

    public boolean hasBlockers() {
        return !blockers.isEmpty();
    }

    /** 是否有需要人处理的事项（缺失/阻断/未知都算）。 */
    public boolean needsAttention() {
        return hasBlockers()
                || privileges.stream().anyMatch(PrivilegeCheck::isProblem)
                || binlogChecks.stream().anyMatch(check -> check.severity() == BinlogCheck.Severity.UNKNOWN);
    }

    public long warningCount() {
        return binlogChecks.stream().filter(check -> check.severity() == BinlogCheck.Severity.WARNING).count();
    }
}
