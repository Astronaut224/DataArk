package com.dataark.server.task.flinksql;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Flink SQL 流式任务的服务端功能闸门。
 *
 * <p>前端隐藏入口只是体验；安全边界必须在服务端。所有新接口在控制器入口先过这里。
 */
@Component
public class FlinkSqlGate {

    private final FlinkSqlProperties properties;

    public FlinkSqlGate(FlinkSqlProperties properties) {
        this.properties = properties;
    }

    public boolean enabled() {
        return properties.active();
    }

    public void requireEnabled() {
        if (!enabled()) {
            throw new DisabledException();
        }
    }

    /** 开关关闭时的业务异常（映射为 403 + {@code FLINK_SQL_DISABLED}）。 */
    public static class DisabledException extends RuntimeException {

        public DisabledException() {
            super("本环境未启用 Flink SQL 流式任务能力（dataark.flink-sql.enabled=false），请联系管理员在服务端开启");
        }

        public HttpStatus status() {
            return HttpStatus.FORBIDDEN;
        }
    }
}
