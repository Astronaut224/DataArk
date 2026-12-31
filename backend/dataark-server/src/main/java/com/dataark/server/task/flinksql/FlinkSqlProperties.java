package com.dataark.server.task.flinksql;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Flink SQL 流式任务功能开关（{@code dataark.flink-sql.*}）。
 *
 * <p>默认关闭；与 {@code dataark.etl.enabled} 独立。关闭时入口隐藏、所有
 * {@code /api/v1/flink-sql/**} 接口返回 403。
 *
 * <p>自 ADR-0066 起，本配置只作为**默认值**：管理员可以在「运维中心 → 功能开关」
 * 里运行时覆盖（库表 {@code feature_switch}）；没有覆盖行时跟随这里。
 * 能力闸门请读 {@code FlinkSqlGate}（经 {@code FeatureSwitchService}），不要直接读本类。
 */
@ConfigurationProperties(prefix = "dataark.flink-sql")
public record FlinkSqlProperties(Boolean enabled) {

    /** 是否启用 Flink SQL 流式任务能力（默认关闭）。 */
    public boolean active() {
        return enabled != null && enabled;
    }
}
