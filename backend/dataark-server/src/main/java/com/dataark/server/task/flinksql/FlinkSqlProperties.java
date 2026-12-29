package com.dataark.server.task.flinksql;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Flink SQL 流式任务功能开关（{@code dataark.flink-sql.*}）。
 *
 * <p>默认关闭；与 {@code dataark.etl.enabled} 独立。关闭时入口隐藏、所有
 * {@code /api/v1/flink-sql/**} 接口返回 403。
 */
@ConfigurationProperties(prefix = "dataark.flink-sql")
public record FlinkSqlProperties(Boolean enabled) {

    /** 是否启用 Flink SQL 流式任务能力（默认关闭）。 */
    public boolean active() {
        return enabled != null && enabled;
    }
}
