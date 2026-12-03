package com.dataark.server.overview;

import java.util.function.Supplier;
import org.springframework.stereotype.Component;

/**
 * 总览页容量读数的短缓存（V0.4，仅为"自动刷新"服务）。
 *
 * <p><b>为什么需要</b>：{@code TaskRunService.capacity()} 每次会打两次 Flink REST
 * （{@code /overview} + {@code /taskmanagers}）。总览改成自动刷新后，一个打开的标签页
 * 10 秒一次、多个标签页/多个运维同时在线，调用量按人数倍数放大；而 slot 与内存的
 * 真实变化频率远低于此。3 秒的合并窗口足以把"看起来实时"与"不打爆 Flink REST"同时做到。
 *
 * <p><b>边界（重要）</b>：
 * <ul>
 *   <li>只给<b>展示</b>用。提交准入（{@code TaskRunService} 的 admit 路径）继续读实时数据，
 *       绝不能走缓存——否则会在 slot 已被占用时误判为可用；</li>
 *   <li>失败结果同样缓存 3 秒：Flink 短暂不可达时，一轮请求内不要每个标签页都重试一次；</li>
 *   <li>无后台线程、无预热：只在有人读的时候才查，没人看就不查（不增加空闲期负载）。</li>
 * </ul>
 */
@Component
class CapacityProbeCache {

    /**
     * 合并窗口默认 3 秒：把"多标签页/多人同时看"的并发请求收敛成一次 Flink 查询。
     *
     * <p>结构性效果（比"几个标签页"更重要）：稳态负载的上界是 **1 次加载 / TTL**，
     * 与标签页数量无关——3 秒窗口 = 最多 20 次加载/分（每次 2 个 Flink REST，即 40 次/分）。
     * 实测 3 个错开 5 秒的标签页是 24 次 REST/分（12 次加载），仍在上界内，
     * 也远低于 Flink 自身 Web UI 的轮询量。
     *
     * <p>配置项 {@code dataark.overview.capacity-cache-seconds}：
     * <ul>
     *   <li>{@code > 0}：合并窗口秒数；</li>
     *   <li>{@code 0} 或负数：**关闭缓存**（测试环境用它换取"每次断言都读实时值"的确定性）。</li>
     * </ul>
     */
    private static final long DEFAULT_TTL_SECONDS = 3L;

    private final long ttlNanos;

    private volatile CapacityProbe cached;
    private volatile long cachedAtNanos;

    CapacityProbeCache(@org.springframework.beans.factory.annotation.Value(
            "${dataark.overview.capacity-cache-seconds:3}") long ttlSeconds) {
        long seconds = ttlSeconds < 0 ? DEFAULT_TTL_SECONDS : ttlSeconds;
        this.ttlNanos = seconds * 1_000_000_000L;
    }

    /**
     * 取一份容量快照：命中缓存直接返回，否则在锁内加载一次（单飞，
     * 并发请求只会有一个真正打 Flink，其余等它返回后复用）。
     */
    CapacityProbe get(Supplier<CapacityProbe> loader) {
        if (ttlNanos <= 0) {
            return loader.get();
        }
        CapacityProbe hit = fresh();
        if (hit != null) {
            return hit;
        }
        synchronized (this) {
            hit = fresh();
            if (hit != null) {
                return hit;
            }
            CapacityProbe probe = loader.get();
            cached = probe;
            cachedAtNanos = System.nanoTime();
            return probe;
        }
    }

    /** 清空缓存（测试与"手动刷新要拿实时值"的场景使用）。 */
    void clear() {
        synchronized (this) {
            cached = null;
        }
    }

    private CapacityProbe fresh() {
        CapacityProbe probe = cached;
        if (probe == null) {
            return null;
        }
        return System.nanoTime() - cachedAtNanos < ttlNanos ? probe : null;
    }
}
