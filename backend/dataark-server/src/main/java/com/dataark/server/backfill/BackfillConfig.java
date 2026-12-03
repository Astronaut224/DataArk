package com.dataark.server.backfill;

import com.dataark.server.backfill.load.DorisStreamLoadClient;
import com.dataark.server.backfill.load.HttpDorisStreamLoadClient;
import com.dataark.server.backfill.source.BackfillSourceReader;
import com.dataark.server.backfill.source.JdbcBackfillSourceReader;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 补数执行线程池。
 *
 * <p>刻意保持**小并发**：补数是重活（源库扫描 + Doris 导入），并发过高会拖垮源库；
 * 需要更大吞吐时应先做容量评估（见 DEVELOPMENT-PROGRESS.md 附录 A B07）。
 */
@Configuration
public class BackfillConfig {

    @Bean(name = "backfillExecutor", destroyMethod = "shutdown")
    public java.util.concurrent.ExecutorService backfillExecutor() {
        return Executors.newFixedThreadPool(2, runnable -> {
            Thread thread = new Thread(runnable, "dataark-backfill");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** 生产实现：JDBC 只读源读取。 */
    @Bean
    public BackfillSourceReader backfillSourceReader() {
        return new JdbcBackfillSourceReader();
    }

    /** 生产实现：HTTP Stream Load。 */
    @Bean
    public DorisStreamLoadClient dorisStreamLoadClient() {
        return new HttpDorisStreamLoadClient();
    }

    /** 服务层只依赖 Executor 接口，测试可注入同步实现。 */
    @Bean
    public Executor backfillRunnableExecutor(java.util.concurrent.ExecutorService backfillExecutor) {
        return backfillExecutor;
    }
}
