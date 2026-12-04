package com.dataark.server.datasource.probe;

/**
 * 连接测试中的一个步骤结果。
 *
 * @param name       步骤名（如「TCP 连通性」）
 * @param status     结论
 * @param detail     可读说明；失败原因经过脱敏，不含主机账号密码之外的信息
 *
 * <p>{@code WARN} 表示连接可用、但 CDC 前置条件不满足：页面必须逐条展示，不能折叠成一句"成功"。
 * @param durationMs 耗时（毫秒）
 */
public record ProbeStep(String name, ProbeStatus status, String detail, long durationMs) {

    public static ProbeStep pass(String name, String detail, long durationMs) {
        return new ProbeStep(name, ProbeStatus.PASS, detail, durationMs);
    }

    public static ProbeStep fail(String name, String detail, long durationMs) {
        return new ProbeStep(name, ProbeStatus.FAIL, detail, durationMs);
    }

    /** 连得上、但按当前配置用不起来（缺 CDC 权限、binlog 配置不合格）。不短路后续步骤。 */
    public static ProbeStep warn(String name, String detail, long durationMs) {
        return new ProbeStep(name, ProbeStatus.WARN, detail, durationMs);
    }

    public static ProbeStep skipped(String name, String detail) {
        return new ProbeStep(name, ProbeStatus.SKIPPED, detail, 0L);
    }
}
