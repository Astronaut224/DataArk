package com.dataark.server.query;

import java.util.concurrent.Semaphore;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 只读查询的并发闸门（ADR-0042）。
 *
 * <p>为什么用信号量而不是线程池排队：查询是**用户主动发起、同步等待结果**的请求，
 * 排队只会让浏览器一直转圈最后超时，还不如直接告诉他"查不过来了，稍后再试"。
 *
 * <p>为什么全局只有几个许可：每个并发查询都占一条数据库连接与一份结果内存，
 * 单实例平台没有理由同时扛几十个查询。
 */
@Configuration
@EnableConfigurationProperties({QueryProperties.class, com.dataark.server.task.TaskProperties.class})
public class QueryConfig {

    @Bean
    public Semaphore queryConcurrencyGate(QueryProperties properties) {
        return new Semaphore(properties.concurrency(), true);
    }
}
