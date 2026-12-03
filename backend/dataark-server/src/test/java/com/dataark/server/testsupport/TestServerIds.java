package com.dataark.server.testsupport;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 测试专用 server-id 分配器。
 *
 * <p>背景：多个 {@code @SpringBootTest} 测试类会共享同一个 Spring 上下文与同一个 SQLite
 * 测试库（上下文缓存键相同），任务会跨类累积。若各测试用
 * {@code 30000 + random % 10000} 之类的随机值，跨类撞号会变成偶发失败
 * （表现为「serverId 已被任务 xxx 占用」），CI 上尤其难复现。
 *
 * <p>这里用同一 JVM 内单调递增的计数器，保证测试之间不会撞号；取值为纯数字，
 * 满足 {@code source.server-id} 的格式校验。生产代码不使用本类。
 */
public final class TestServerIds {

    private static final AtomicInteger NEXT = new AtomicInteger(20000);

    private TestServerIds() {
    }

    /** 返回一个测试内唯一的 server-id。 */
    public static String next() {
        return String.valueOf(NEXT.getAndIncrement());
    }
}
