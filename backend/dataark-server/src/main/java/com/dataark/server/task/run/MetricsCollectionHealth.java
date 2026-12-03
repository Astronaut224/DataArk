package com.dataark.server.task.run;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.stereotype.Component;

/**
 * 指标采集的健康状态（V0.3.0）。
 *
 * <p>为什么需要它：采集失败在设计上被静默跳过（观测链路不能反过来影响同步主链路），
 * 代价是"采集坏了没人喊"。这个组件把"连续失败"累计出来，让首页能显式报警——
 * 否则指标会悄悄停更，而用户看到的还是最后一次的正常数字。
 *
 * <p>为什么放内存：这是"本轮进程内的采集健康"，重启后重新计数即可；
 * 写库反而会引入"上一次部署的失败"这类噪音。
 */
@Component
public class MetricsCollectionHealth {

    /** 连续失败达到这个轮次才报警：偶发一次 REST 抖动不该刷红。 */
    private static final int DEGRADED_THRESHOLD = 3;

    public enum State {
        /** 最近一轮采集成功（或没有需要采集的作业） */
        OK,
        /** 连续多轮全部失败 */
        DEGRADED,
        /** 引擎未配置，从未采集过 */
        NOT_COLLECTING
    }

    private final AtomicInteger consecutiveFailures = new AtomicInteger();
    private final AtomicReference<Instant> lastSuccessAt = new AtomicReference<>();
    private final AtomicReference<String> lastError = new AtomicReference<>();
    private volatile boolean engineConfigured = true;

    /** 本轮：有作业需要采集且至少成功一次。 */
    public void recordSuccess(int collected) {
        consecutiveFailures.set(0);
        lastError.set(null);
        if (collected > 0) {
            lastSuccessAt.set(Instant.now());
        }
    }

    /** 本轮：有作业需要采集但全部失败。 */
    public void recordFailure(String reason) {
        consecutiveFailures.incrementAndGet();
        lastError.set(reason);
    }

    /** 引擎未配置：不是"失败"，清空计数避免误报。 */
    public void recordNotConfigured() {
        engineConfigured = false;
        consecutiveFailures.set(0);
        lastError.set(null);
    }

    public void recordConfigured() {
        engineConfigured = true;
    }

    public State state() {
        if (!engineConfigured) {
            return State.NOT_COLLECTING;
        }
        return consecutiveFailures.get() >= DEGRADED_THRESHOLD ? State.DEGRADED : State.OK;
    }

    public int consecutiveFailures() {
        return consecutiveFailures.get();
    }

    public Instant lastSuccessAt() {
        return lastSuccessAt.get();
    }

    public String lastError() {
        return lastError.get();
    }
}
