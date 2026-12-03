package com.dataark.server.task.run;

import com.dataark.server.task.engine.CdcEngineClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 运行状态巡检调度器（B18）。
 *
 * <p>解决的问题：平台状态此前**只能靠人点刷新**。作业在 Flink 侧失败/被外部取消后，
 * 平台会一直显示「运行中」——监控不可信，而且 B14 里"保存点稍后刷新可见"也要人手动点。
 *
 * <p>为什么用轮询而不是事件：作业结束的信号在 Flink 侧，我们没有可靠回调
 * （Flink 的 REST 没有推送）。轮询实现简单、可自愈：平台重启后照样能推进到真实状态。
 * 这与 {@link RunQueueScheduler} 的取舍一致。
 *
 * <p>代价控制：
 * <ul>
 *   <li>只查**活跃** run（SUBMITTING/RUNNING/STOPPING），终态一律跳过；</li>
 *   <li>引擎未配置时直接返回，不发请求；</li>
 *   <li>单条失败只记日志，不影响同轮其它 run（作业失败不能让巡检整体停摆）。</li>
 * </ul>
 */
@Component
public class RunStatusScheduler {

    private static final Logger log = LoggerFactory.getLogger(RunStatusScheduler.class);

    private final boolean statusPollingEnabled;

    private final TaskRunService runService;
    private final CdcEngineClient engineClient;

    public RunStatusScheduler(TaskRunService runService, CdcEngineClient engineClient,
                              @org.springframework.beans.factory.annotation.Value(
                                      "${dataark.engine.status-poll-enabled:true}") boolean statusPollingEnabled) {
        this.runService = runService;
        this.engineClient = engineClient;
        this.statusPollingEnabled = statusPollingEnabled;
    }

    @Scheduled(fixedDelayString = "${dataark.engine.status-interval-seconds:30}000")
    public void tick() {
        if (!statusPollingEnabled) {
            return;
        }
        // 用 client 的 configured() 而不是 properties：服务层判断"引擎可用"一直走 client，
        // 两处各判一次会漂移（测试里就出现过 properties 没配、client 已配的情况）
        if (!engineClient.configured()) {
            // 没配引擎就没有可"收敛"的作业；每轮打日志会很吵，这里静默跳过
            return;
        }
        try {
            int converged = runService.reconcileActiveStates();
            // 状态收敛后再采指标：作业刚变成 RUNNING 的那一轮就能拿到第一批读数
            runService.collectMetrics();
            // checkpoint 单独一轮：端点不同、失败语义不同（404 表示作业已不在集群）
            runService.collectCheckpoints();
            if (converged > 0) {
                log.info("状态巡检：本轮有 {} 个运行状态发生变化", converged);
            }
        } catch (RuntimeException e) {
            // 调度器不能因单次异常停摆：记录后等下一轮
            log.warn("状态巡检失败，将在下一轮重试：{}", e.getMessage());
        }
    }
}
