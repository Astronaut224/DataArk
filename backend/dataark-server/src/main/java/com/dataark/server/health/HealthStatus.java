package com.dataark.server.health;

import java.time.Instant;

/**
 * 健康检查负载。
 *
 * <p>语义说明：{@code status = UP} 只代表管理端进程已启动并能处理请求（liveness），
 * 不代表 MySQL / Doris / Flink 等外部依赖可用。外部依赖分级探测在 T002 及之后引入。
 *
 * @param status        进程状态，T001 仅返回 {@code UP}
 * @param application   工程标识，固定为 {@code dataark-server}
 * @param version       发布标签（交付包 {@code --tag}），由打包时注入，未注入为 {@code unknown}
 * @param commit        git 提交短 SHA（工作区不干净时带 {@code +dirty}），未注入为 {@code unknown}
 * @param buildTime     构建时间（UTC ISO-8601），未注入为 {@code unknown}
 * @param profile       当前 Spring 激活 profile，未显式指定时为 {@code default}
 * @param javaVersion   运行时 JDK 版本
 * @param startedAt     进程启动时间（UTC）
 * @param uptimeSeconds 已运行秒数
 */
public record HealthStatus(
        String status,
        String application,
        String version,
        String commit,
        String buildTime,
        String profile,
        String javaVersion,
        Instant startedAt,
        long uptimeSeconds) {
}
