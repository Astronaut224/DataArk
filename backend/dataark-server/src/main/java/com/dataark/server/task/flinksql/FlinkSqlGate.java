package com.dataark.server.task.flinksql;

import com.dataark.server.feature.FeatureKey;
import com.dataark.server.feature.FeatureSwitchService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Flink SQL 流式任务的服务端功能闸门。
 *
 * <p>前端隐藏入口只是体验；安全边界必须在服务端。所有新接口在控制器入口先过这里。
 *
 * <p>开关来源（ADR-0066）：**运维中心 → 功能开关**的运行时值（库覆盖优先），
 * 没有覆盖时跟随配置文件 {@code dataark.flink-sql.enabled} 的默认值。
 * 管理员在页面切换后下一次请求立即生效，无需重启。
 */
@Component
public class FlinkSqlGate {

    private final FeatureSwitchService featureSwitches;

    public FlinkSqlGate(FeatureSwitchService featureSwitches) {
        this.featureSwitches = featureSwitches;
    }

    public boolean enabled() {
        return featureSwitches.enabled(FeatureKey.FLINK_SQL);
    }

    public void requireEnabled() {
        if (!enabled()) {
            throw new DisabledException();
        }
    }

    /** 开关关闭时的业务异常（映射为 403 + {@code FLINK_SQL_DISABLED}）。 */
    public static class DisabledException extends RuntimeException {

        public DisabledException() {
            super("本环境未启用 Flink SQL 流式任务能力：请联系管理员在「运维中心 → 功能开关」开启"
                    + "（配置文件 dataark.flink-sql.enabled 仅作为默认值）");
        }

        public HttpStatus status() {
            return HttpStatus.FORBIDDEN;
        }
    }
}
