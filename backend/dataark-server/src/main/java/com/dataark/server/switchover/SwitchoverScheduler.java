package com.dataark.server.switchover;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 切换推进调度器（B04）。
 *
 * <p>为什么用巡检而不是在一次请求里做完：settle 窗口、等新作业起来、等旧作业停干净——
 * 每一步都要等外部系统（Flink），放请求里会超时；状态落库后巡检推进 = 进程重启可继续，
 * 与 B02 状态收敛、B18 编排同源思路。
 */
@Component
public class SwitchoverScheduler {

    private static final Logger log = LoggerFactory.getLogger(SwitchoverScheduler.class);

    private final SwitchoverService switchoverService;
    private final boolean enabled;

    public SwitchoverScheduler(
            SwitchoverService switchoverService,
            @Value("${dataark.switchover.enabled:true}") boolean enabled) {
        this.switchoverService = switchoverService;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelayString = "${dataark.switchover.interval-seconds:10}000")
    public void tick() {
        if (!enabled) {
            return;
        }
        try {
            int changed = switchoverService.tick();
            if (changed > 0) {
                log.info("切换推进：本轮有 {} 条状态变化", changed);
            }
        } catch (RuntimeException e) {
            // 调度器不能因单次异常停摆：切换有落库状态，下一轮继续
            log.warn("切换巡检失败，将在下一轮重试：{}", e.getMessage());
        }
    }
}
