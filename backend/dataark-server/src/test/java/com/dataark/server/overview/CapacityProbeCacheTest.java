package com.dataark.server.overview;

import static org.assertj.core.api.Assertions.assertThat;

import com.dataark.server.task.run.CapacityView;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 总览容量读数的合并缓存（V0.4）。
 *
 * <p>这个缓存存在的唯一理由：总览自动刷新后，每次请求原本要打两次 Flink REST
 * （{@code /overview} + {@code /taskmanagers}）。缓存要证明两件事：
 * <b>窗口内只查一次</b>，以及 <b>能关掉</b>（测试与排障需要确定性）。
 */
class CapacityProbeCacheTest {

    private static CapacityProbe probe(int slotsAvailable) {
        return new CapacityProbe(
                new CapacityView(true, 2, slotsAvailable, 2, 0, 0, "ok", 4, 2048, 512, 512, true),
                "OK");
    }

    @Test
    @DisplayName("窗口内多次读取只真正查询一次（这是不打爆 Flink REST 的前提）")
    void cachesWithinWindow() {
        CapacityProbeCache cache = new CapacityProbeCache(3);
        AtomicInteger loads = new AtomicInteger();

        for (int i = 0; i < 5; i++) {
            cache.get(() -> {
                loads.incrementAndGet();
                return probe(2);
            });
        }

        assertThat(loads.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("窗口过期后重新查询，不会永远返回第一次的快照")
    void reloadsAfterWindow() throws InterruptedException {
        // 1 秒窗口：不为测试单独开注入时钟的口子，宁可让这个用例老实等 1.1 秒
        CapacityProbeCache cache = new CapacityProbeCache(1);
        AtomicInteger loads = new AtomicInteger();

        assertThat(cache.get(() -> {
            loads.incrementAndGet();
            return probe(2);
        }).view().slotsAvailable()).isEqualTo(2);

        Thread.sleep(1100);

        // 集群真的变了：过期后必须能读到新值，否则界面会一直显示旧 slot
        assertThat(cache.get(() -> {
            loads.incrementAndGet();
            return probe(1);
        }).view().slotsAvailable()).isEqualTo(1);
        assertThat(loads.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("ttl=0 表示关闭缓存：测试与排障需要每次都读实时值")
    void zeroTtlDisablesCache() {
        CapacityProbeCache cache = new CapacityProbeCache(0);
        AtomicInteger loads = new AtomicInteger();

        cache.get(() -> {
            loads.incrementAndGet();
            return probe(2);
        });
        cache.get(() -> {
            loads.incrementAndGet();
            return probe(2);
        });

        assertThat(loads.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("并发请求只有一个真的去打 Flink（单飞），其余复用同一份快照")
    void concurrentReadsCoalesceToOneLoad() throws Exception {
        CapacityProbeCache cache = new CapacityProbeCache(3);
        AtomicInteger loads = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(8);
        ExecutorService pool = Executors.newFixedThreadPool(8);

        try {
            for (int i = 0; i < 8; i++) {
                pool.execute(() -> {
                    try {
                        start.await();
                        cache.get(() -> {
                            loads.incrementAndGet();
                            // 模拟一次慢查询，让其它线程真的在等锁
                            try {
                                Thread.sleep(50);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                            return probe(2);
                        });
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }

        assertThat(loads.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("clear() 之后重新查询：手动刷新要能拿到实时值")
    void clearForcesReload() {
        CapacityProbeCache cache = new CapacityProbeCache(3);
        AtomicInteger loads = new AtomicInteger();
        cache.get(() -> {
            loads.incrementAndGet();
            return probe(2);
        });

        cache.clear();
        cache.get(() -> {
            loads.incrementAndGet();
            return probe(2);
        });

        assertThat(loads.get()).isEqualTo(2);
    }
}
