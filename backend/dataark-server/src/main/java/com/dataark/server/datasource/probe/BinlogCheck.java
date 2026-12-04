package com.dataark.server.datasource.probe;

/**
 * 单条 binlog 配置的预检结论。
 *
 * @param variable    系统变量名（如 {@code log_bin}）
 * @param actual      源库实际值
 * @param expected    平台要求的值
 * @param severity    OK / WARNING（建议项）/ BLOCKER（不满足就跑不起来）/ UNKNOWN（没读到）
 * @param needsRestart 是否必须改配置文件并重启 mysqld 才能生效
 * @param remedy      具体动作（含可执行语句或配置项）
 */
public record BinlogCheck(
        String variable,
        String actual,
        String expected,
        Severity severity,
        boolean needsRestart,
        String remedy) {

    public enum Severity {
        OK,
        WARNING,
        BLOCKER,
        UNKNOWN
    }

    public boolean isBlocker() {
        return severity == Severity.BLOCKER;
    }
}
