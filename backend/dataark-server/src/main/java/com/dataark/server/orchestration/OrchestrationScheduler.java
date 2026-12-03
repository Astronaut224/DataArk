package com.dataark.server.orchestration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 编排推进调度器（B18）。
 *
 * <p>为什么用巡检推进而不是在一次请求里顺序执行：
 * 「停实时」要等 Flink 收敛（可能几十秒），「补数」可能跑几分钟到几十分钟。
 * 放在请求里做会让 HTTP 超时，进程重启还会把编排丢在中间状态。
 * 每轮只推进一步、状态落库，所以重启后能继续——与 B02 的状态收敛同源思路。
 */
@Component
public class OrchestrationScheduler {

    private static final Logger log = LoggerFactory.getLogger(OrchestrationScheduler.class);

    private final OrchestrationService orchestrationService;
    private final boolean enabled;

    public OrchestrationScheduler(
            OrchestrationService orchestrationService,
            @org.springframework.beans.factory.annotation.Value(
                    "${dataark.orchestration.enabled:true}") boolean enabled) {
        this.orchestrationService = orchestrationService;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelayString = "${dataark.orchestration.interval-seconds:10}000")
    public void tick() {
        if (!enabled) {
            return;
        }
        try {
            int advanced = orchestrationService.tick();
            if (advanced > 0) {
                log.info("编排推进：本轮有 {} 条状态变化", advanced);
            }
        } catch (RuntimeException e) {
            // 调度器不能因单次异常停摆：编排本身有状态，下一轮继续
            log.warn("编排巡检失败，将在下一轮重试：{}", e.getMessage());
        }
    }
}
