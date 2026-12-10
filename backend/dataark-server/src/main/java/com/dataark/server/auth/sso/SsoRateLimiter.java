package com.dataark.server.auth.sso;

import java.util.concurrent.Semaphore;
import org.springframework.stereotype.Component;

/**
 * 换票接口的限流（公开接口必须有限流）。
 *
 * <p>两道闸，各管一件事：
 * <ol>
 *   <li><b>令牌桶</b>：限制「单位时间能发起多少次换票」。挡的是脚本批量刷——每次换票都会向身份源
 *       发起一次出站请求，公开接口 + 出站请求 = 天然的放大面；</li>
 *   <li><b>在飞信号量</b>：限制「同时有多少笔正在等身份源」。每笔最长 5 秒，若不限在飞数量，
 *       200 个并发就能把 Servlet 线程池占满，症状是**整站**（不只是登录）不可用。</li>
 * </ol>
 *
 * <p><b>为什么不用 per-IP 限流</b>：本平台是同源反代部署（Nginx → dataark-server），而仓库**没有**
 * 配置 {@code server.forward-headers-strategy}，所以 {@code getRemoteAddr()} 拿到的是反代容器 IP——
 * per-IP 会退化成"全体用户共用一个 10 次/分钟"，高峰集体登录必然误伤；而 {@code X-Forwarded-For}
 * 在 Nginx 侧是 {@code $proxy_add_x_forwarded_for}（**追加**），客户端自带一个值就能每次换 key，
 * 限流形同虚设。两害相权，改成全局桶：宁可误伤极端突发，也不能误伤正常上班高峰。
 */
@Component
public class SsoRateLimiter {

    private final SsoProperties properties;

    /** 当前可用的令牌（允许小数，按时间连续补充）。 */
    private double tokens;
    /** 上次补充时间。 */
    private long lastRefillNanos;
    private final Semaphore inflight;

    public SsoRateLimiter(SsoProperties properties) {
        this.properties = properties;
        this.inflight = new Semaphore(properties.maxInflight());
        this.tokens = properties.rateLimitBurst();
        this.lastRefillNanos = System.nanoTime();
    }

    /**
     * 取一个令牌并占一个在飞许可。
     *
     * <p>两步合成一个方法是有意的：调用方拿不到令牌就什么都不用回滚；拿到令牌后**必须**
     * 在 finally 里 {@link #release()}，否则许可会被永久吃掉，最终所有登录都 429。
     *
     * @return true 表示成功占用；false 表示被限流（调用方应回 429）
     */
    public boolean tryAcquire() {
        if (!inflight.tryAcquire()) {
            return false;
        }
        if (!takeToken()) {
            // 没拿到令牌就把刚占的许可还回去，否则被限流的请求会泄漏一个许可
            inflight.release();
            return false;
        }
        return true;
    }

    /** 归还在飞许可（令牌不归还：令牌表达的是"允许多少次"，不是"多少个在跑"）。 */
    public void release() {
        inflight.release();
    }

    private synchronized boolean takeToken() {
        refill();
        if (tokens >= 1.0) {
            tokens -= 1.0;
            return true;
        }
        return false;
    }

    private void refill() {
        long now = System.nanoTime();
        long elapsed = now - lastRefillNanos;
        if (elapsed <= 0) {
            return;
        }
        double perNano = properties.rateLimitPerMinute() / 60_000_000_000.0d;
        tokens = Math.min(properties.rateLimitBurst(), tokens + elapsed * perNano);
        lastRefillNanos = now;
    }

    /**
     * 清空到满桶状态。
     *
     * <p>只给测试用：本类是单例 Bean，测试方法之间共享状态，一次"打满桶"的限流用例会让
     * 后续用例莫名 429——不重置的话测试会变成顺序相关的不稳定测试。
     */
    void reset() {
        synchronized (this) {
            tokens = properties.rateLimitBurst();
            lastRefillNanos = System.nanoTime();
        }
        inflight.drainPermits();
        inflight.release(properties.maxInflight());
    }

    /** 仅测试/运维观察用。 */
    int availableInflight() {
        return inflight.availablePermits();
    }
}
