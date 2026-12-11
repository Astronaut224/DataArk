package com.dataark.server.backfill;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * 启动时收敛「进程死亡时遗留的补数作业」（2026-12-11 真机实测发现）。
 *
 * <p><b>缺陷现场</b>：补数执行到一半 {@code docker kill} 平台进程，重启后作业状态仍是
 * {@code RUNNING}，message 还是死进程留下的「执行中：分片 0 已加载 6000 行」。
 * 后果：界面显示"正在跑"、用户以为还要等，实际上没有任何线程在执行；而且
 * {@code retry-failed} 只认 FAILED 分片，于是这个作业既不会前进也重试不了——**永久卡死**。
 *
 * <p><b>为什么启动时一定能判定为孤儿</b>：{@link ApplicationRunner} 在任何用户请求之前执行，
 * 此刻本进程还没有启动过任何补数执行线程，所以库里所有 {@code PLANNED/RUNNING} 的作业
 * 必然属于上一个已死的进程。这个不变量让收敛不需要心跳/租约就能判准。
 *
 * <p><b>收敛语义</b>：在飞分片 → {@code FAILED}（保留 predicate 与 rows 统计），
 * 作业 → {@code PARTIAL}（有分片成功时）或 {@code FAILED}；两者都可由
 * {@code POST /backfills/{id}/retry-failed} 继续。为什么安全：每批 Stream Load 用固定 label，
 * 重跑同一批不会写重（label 幂等已真机验证）。
 */
@Component
public class BackfillInterruptedStartup implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(BackfillInterruptedStartup.class);

    /** 写进分片/作业的说法，必须在界面上能看懂"为什么停了、怎么继续"。 */
    static final String INTERRUPTED_REASON =
            "平台重启导致本次执行中断（执行线程已不存在）。可用「重试失败分片」继续；"
                    + "同一批数据使用相同 label，重跑不会产生重复行。";

    private final BackfillRepository repository;

    public BackfillInterruptedStartup(BackfillRepository repository) {
        this.repository = repository;
    }

    @Override
    public void run(ApplicationArguments args) {
        List<String> unfinished = repository.findUnfinishedJobIds();
        if (unfinished.isEmpty()) {
            return;
        }
        for (String jobId : unfinished) {
            int shards = repository.markInterruptedShards(jobId, INTERRUPTED_REASON);
            // 有分片成功过 ⇒ PARTIAL（只重跑失败的）；一个都没成功 ⇒ FAILED（重跑全部）
            boolean anySucceeded = repository.findShards(jobId).stream()
                    .anyMatch(shard -> shard.status() == ShardStatus.SUCCEEDED);
            BackfillStatus target = anySucceeded ? BackfillStatus.PARTIAL : BackfillStatus.FAILED;
            repository.markJobInterrupted(jobId, target, INTERRUPTED_REASON);
            log.warn("补数作业 {} 在上次进程退出时仍在执行，已收敛为 {}（在飞分片 {} 个标记为 FAILED 可重试）",
                    jobId, target, shards);
        }
    }
}
