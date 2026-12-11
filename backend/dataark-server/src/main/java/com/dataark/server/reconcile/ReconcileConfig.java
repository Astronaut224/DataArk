package com.dataark.server.reconcile;

import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 核对相关 Bean。
 *
 * <p>为什么区分 source/sink 两个 reader：两侧协议虽然都是 MySQL 协议，
 * 但语义不同（源端是生产库、目标端是 Doris），分开命名便于替换实现与在测试里分别打桩。
 */
@Configuration
@EnableConfigurationProperties(ReconcileProperties.class)
public class ReconcileConfig {

    /** 源端读取（MySQL）。 */
    @Bean(name = "reconcileSourceReader")
    public ReconcileRowSource reconcileSourceReader() {
        return new JdbcReconcileRowSource();
    }

    /** 目标端读取（Doris，走 MySQL 协议 9030）。 */
    @Bean(name = "reconcileSinkReader")
    public ReconcileRowSource reconcileSinkReader() {
        return new JdbcReconcileRowSource();
    }

    /**
     * 核对执行线程池。
     *
     * <p>固定 2 个：核对是重查询，同时跑太多会压到源库；
     * 需要更高吞吐应排队而不是加线程（与补数同样的取舍）。
     */
    @Bean(name = "reconcileExecutor")
    public Executor reconcileExecutor() {
        return Executors.newFixedThreadPool(2, runnable -> {
            Thread thread = new Thread(runnable, "dataark-reconcile");
            thread.setDaemon(true);
            return thread;
        });
    }
}
