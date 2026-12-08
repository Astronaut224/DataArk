package com.dataark.server.recovery;

import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 恢复会话的执行器（ADR-0057 / B69 A2）。
 *
 * <p>**只有一个线程**，这是刻意的：
 * <ul>
 *   <li>每次提交最长 180 秒（CLI 要读表结构、探测时区、让 Flink 接受），
 *       几十个任务并行会把 JobManager 打满——恢复本身反倒成了故障源；</li>
 *   <li>SQLite 是单写者模型，串行写更稳；</li>
 *   <li>串行才有"进度"可言：人能看到已经跑到第几个。</li>
 * </ul>
 *
 * <p>为什么不让调度器线程池代劳：恢复必须在**进程内**受控（可取消、可观察），
 * 与 30 秒一轮的巡检混在一起会让"这一轮到底在干什么"变得说不清。
 */
@Configuration
public class RecoveryConfig {

    @Bean(name = "recoveryExecutor")
    public Executor recoveryExecutor() {
        return Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "dataark-recovery");
            thread.setDaemon(true);
            return thread;
        });
    }
}
