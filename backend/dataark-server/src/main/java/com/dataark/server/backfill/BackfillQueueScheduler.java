package com.dataark.server.backfill;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 补数队列推进器：前一个作业结束后，自动拉起同一任务里排队的下一个。
 *
 * <p>为什么需要它：补数按表排队（同一任务同时只允许一条 RUNNING）。
 * 如果只靠用户手动点「开始」，多表补数就又回到「跑完一张再点下一张」。
 *
 * <p>为什么固定 3 秒而不是可配间隔：{@code @Scheduled} 的 fixedDelay 在启动时定型，
 * 做成可配会让"改了配置要重启"变成新的坑；推进本身只是一条很轻的 SQL。
 * 需要临时停掉时用 {@code dataark.backfill.queue-enabled=false}（测试里就是这么关的）。
 */
@Component
public class BackfillQueueScheduler {

    private static final Logger log = LoggerFactory.getLogger(BackfillQueueScheduler.class);

    private static final long WAKE_INTERVAL_MILLIS = 3_000;

    private final BackfillService backfillService;
    private final boolean enabled;

    public BackfillQueueScheduler(
            BackfillService backfillService,
            @Value("${dataark.backfill.queue-enabled:true}") boolean enabled) {
        this.backfillService = backfillService;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelay = WAKE_INTERVAL_MILLIS)
    public void tick() {
        if (!enabled) {
            return;
        }
        try {
            int started = backfillService.drainQueue();
            if (started > 0) {
                log.info("补数队列推进：本次启动 {} 个作业", started);
            }
        } catch (RuntimeException e) {
            // 巡检不能因为一次异常就停摆
            log.warn("补数队列推进失败：{}", e.getMessage());
        }
    }
}
