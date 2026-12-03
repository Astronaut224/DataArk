package com.dataark.server.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 「先起后停」切换配置（B04）。
 *
 * @param defaultSettleSeconds   新作业进入 RUNNING 后，默认还要稳定多久才停旧作业。
 *                               这是一个**下界**而不是精确的“追平判定”（见 ADR-0036 已知限制）
 * @param oldStopTimeoutSeconds  开始停旧作业后，多久还没停干净就判 FAILED（两个作业同时在跑，需人工）
 * @param intervalSeconds        巡检推进间隔
 * @param enabled                是否启用切换巡检（默认 true；关闭后切换停在原地）
 */
@ConfigurationProperties(prefix = "dataark.switchover")
public record SwitchoverProperties(
        Integer defaultSettleSeconds,
        Integer oldStopTimeoutSeconds,
        Integer intervalSeconds,
        Boolean enabled) {

    /** 默认 120 秒：足够覆盖一次 checkpoint 与首批增量，又不至于把切换拖太久。 */
    public int settleSeconds() {
        return defaultSettleSeconds == null || defaultSettleSeconds < 0 ? 120 : defaultSettleSeconds;
    }

    /** 默认 180 秒：B02 巡检 30 秒一轮，正常停止应在 1~2 轮内收敛。 */
    public int oldStopTimeout() {
        return oldStopTimeoutSeconds == null || oldStopTimeoutSeconds <= 0 ? 180 : oldStopTimeoutSeconds;
    }

    public int interval() {
        return intervalSeconds == null || intervalSeconds <= 0 ? 10 : intervalSeconds;
    }

    public boolean pollingEnabled() {
        return enabled == null || enabled;
    }
}
