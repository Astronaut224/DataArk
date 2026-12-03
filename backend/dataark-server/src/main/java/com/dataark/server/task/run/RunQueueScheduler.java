package com.dataark.server.task.run;

import com.dataark.server.engine.EngineSettingsService;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 排队推进调度器（B01）。
 *
 * <p>定时检查 QUEUED 的 run：集群 slot 释放后按先来先服务提交。
 *
 * <p>为什么用轮询而不是事件：作业结束的信号来自 Flink（我们只通过 REST 观察），
 * 没有可靠的回调；轮询实现简单且可自愈（平台重启后照样能推进）。
 *
 * <p><b>节流而不是动态改调度间隔</b>：推进间隔现在可以在「引擎设置」页改（{@code engine_setting}），
 * 但 {@code @Scheduled} 的 fixedDelay 是启动时定型的。所以这里固定每 3 秒醒一次，
 * 只有当"距上次推进"达到生效的间隔才真正推进——改大改小都在下一次 tick 生效，
 * 不需要重启进程（重启会踢掉所有人的登录会话）。
 */
@Component
public class RunQueueScheduler {

    private static final Logger log = LoggerFactory.getLogger(RunQueueScheduler.class);

    /** 唤醒粒度：间隔的最小可感知精度（间隔本身至少 1 秒）。 */
    private static final long WAKE_INTERVAL_MILLIS = 3_000L;

    private final TaskRunService runService;
    private final EngineSettingsService engineSettings;

    private Instant lastAdvance = Instant.EPOCH;

    public RunQueueScheduler(TaskRunService runService, EngineSettingsService engineSettings) {
        this.runService = runService;
        this.engineSettings = engineSettings;
    }

    @Scheduled(fixedDelay = WAKE_INTERVAL_MILLIS)
    public void tick() {
        try {
            int intervalSeconds = engineSettings.current().queueInterval();
            Instant now = Instant.now();
            if (Duration.between(lastAdvance, now).getSeconds() < intervalSeconds) {
                return;
            }
            lastAdvance = now;
            int promoted = runService.drainQueue();
            if (promoted > 0) {
                log.info("排队推进：本次提交 {} 个运行", promoted);
            }
        } catch (RuntimeException e) {
            // 调度器不能因单次异常停摆：记录后等下一轮
            log.warn("排队推进失败，将在下一轮重试：{}", e.getMessage());
        }
    }
}
