package com.dataark.server.datasource;

import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 数据源保存后自动探测的线程池（V0.3.0）。
 *
 * <p>为什么单独一个池：探测要连外部数据库，可能慢到超时。
 * 放在请求线程里会让「保存数据源」按钮卡住十几秒；放到公共池里又可能把跑批任务饿死。
 *
 * <p>为什么只有 1 个线程：保存数据源是低频动作，串行探测反而更安全——
 * 同一个数据源连续保存两次时，后一次探测不会和前一次并发写状态。
 */
@Configuration
public class DataSourceProbeConfig {

    @Bean(name = "datasourceProbeExecutor")
    public Executor datasourceProbeExecutor() {
        return Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "dataark-ds-probe");
            thread.setDaemon(true);
            return thread;
        });
    }
}
