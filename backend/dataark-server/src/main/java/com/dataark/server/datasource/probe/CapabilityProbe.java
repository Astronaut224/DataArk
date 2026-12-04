package com.dataark.server.datasource.probe;

/**
 * 「这条语句我到底能不能执行」的实测结论。
 *
 * <p>为什么需要实测，而不是只解析 {@code SHOW GRANTS} 的文本：MySQL 的角色授权
 * 在 {@code SHOW GRANTS} 里只显示为 {@code GRANT 'role'@'%' TO ...}，**不会展开**，
 * 只看文本会把「通过角色拿到权限」误判成缺权限，等于给 DBA 报假警。
 * 反过来，云上代理账号（ProxySQL / RDS 中间层）的文本可能与实际能力不一致。
 * 所以两者都取，冲突时以实测为准。
 */
public enum CapabilityProbe {
    /** 实测执行成功 */
    OK,
    /** 实测被服务端拒绝（1227） */
    DENIED,
    /** 没测到（建连失败、语句语法不支持、其它异常） */
    UNKNOWN
}
