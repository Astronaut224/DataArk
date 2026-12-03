package com.dataark.server.datasource.probe;

/**
 * 连接测试中的一个步骤结果。
 *
 * @param name       步骤名（如「TCP 连通性」）
 * @param status     结论
 * @param detail     可读说明；失败原因经过脱敏，不含主机账号密码之外的信息
 * @param durationMs 耗时（毫秒）
 */
public record ProbeStep(String name, ProbeStatus status, String detail, long durationMs) {

    public static ProbeStep pass(String name, String detail, long durationMs) {
        return new ProbeStep(name, ProbeStatus.PASS, detail, durationMs);
    }

    public static ProbeStep fail(String name, String detail, long durationMs) {
        return new ProbeStep(name, ProbeStatus.FAIL, detail, durationMs);
    }

    public static ProbeStep skipped(String name, String detail) {
        return new ProbeStep(name, ProbeStatus.SKIPPED, detail, 0L);
    }
}
