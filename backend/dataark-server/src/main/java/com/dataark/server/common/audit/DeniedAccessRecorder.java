package com.dataark.server.common.audit;

import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 越权拒绝（403）的留痕与限流采样（B42，见 ADR-0025）。
 *
 * <p>要同时满足两件相反的事：
 * <ol>
 *   <li><b>必须留痕</b>：查得到「谁在什么时候试过什么不该试的东西」；</li>
 *   <li><b>不能被刷爆</b>：一次越权扫描一分钟几千次，逐条写库会把审计表冲垮，
 *       反而让真正的证据更难找。</li>
 * </ol>
 *
 * <p>做法：按 {@code 操作者|方法|路径} 聚合到固定时间窗，窗口内**第一次立刻落库**
 * （保证「只试一次也已留证」），后续只在内存计数，由定时任务把次数回写到那条记录。
 * 写放大从「每请求一次」降到「每键每窗口 1 次 + 每 15 秒 ≤1 次 UPDATE」。
 *
 * <p>内存有界：键上限默认 1000，超限直接丢弃并计数（丢尾部流量，好过自己成为内存风险）。
 */
@Component
public class DeniedAccessRecorder {

    private static final Logger log = LoggerFactory.getLogger(DeniedAccessRecorder.class);

    /** 审计动作名：查询侧直接按它过滤。 */
    public static final String ACTION = "ACCESS_DENIED";
    /** 资源类型：拒绝发生在「接口」这一层。 */
    public static final String OBJECT_TYPE = "endpoint";
    /** 需要更细原因时，由拒绝方在请求属性里声明（当前仅过滤器层使用）。 */
    public static final String REASON_ATTRIBUTE = "dataark.denied.reason";

    private final AuditLogRepository repository;
    private final Duration window;
    private final int maxKeys;
    private final boolean enabled;

    /** 当前活跃的聚合窗口。 */
    private final Map<Key, Window> windows = new ConcurrentHashMap<>();
    /** 因超出键上限而被丢弃的次数（供运维发现异常，不逐条落库）。 */
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong droppedReported = new AtomicLong();

    public DeniedAccessRecorder(
            AuditLogRepository repository,
            @Value("${dataark.audit.denied-window-seconds:60}") long windowSeconds,
            @Value("${dataark.audit.denied-max-keys:1000}") int maxKeys,
            @Value("${dataark.audit.denied-enabled:true}") boolean enabled) {
        this.repository = repository;
        this.window = Duration.ofSeconds(Math.max(1, windowSeconds));
        this.maxKeys = Math.max(1, maxKeys);
        this.enabled = enabled;
    }

    /**
     * 记录一次被拒绝的访问。
     *
     * @param actor   服务端会话用户名（**绝不接受客户端传入的身份**）
     * @param method  HTTP 方法
     * @param path    请求路径（不含 query string：避免把参数里的敏感值写进审计）
     * @param reason  可读原因
     */
    public void record(String actor, String method, String path, String reason) {
        if (!enabled || actor == null || actor.isBlank()) {
            return;
        }
        String resource = method.toUpperCase() + " " + path;
        Key key = new Key(actor, resource, reason);
        Instant now = Instant.now();

        Window existing = windows.get(key);
        if (existing == null) {
            if (windows.size() >= maxKeys) {
                // 有界：宁可丢尾部，也不让聚合表本身成为内存风险
                dropped.incrementAndGet();
                return;
            }
            Window fresh = new Window(now);
            Window raced = windows.putIfAbsent(key, fresh);
            if (raced == null) {
                persistFirst(key, fresh);
                return;
            }
            // 并发下别人先建好了：落到下面的统一分支处理（不能直接返回，否则丢计数）
            existing = raced;
        }

        synchronized (existing) {
            if (existing.expired(now, window)) {
                // 窗口滚动：先把旧窗口的最终次数写回，再开新窗口并落一条新记录
                flushOne(key, existing);
                Window fresh = new Window(now);
                windows.put(key, fresh);
                persistFirst(key, fresh);
            } else {
                existing.bump();
            }
        }
    }

    /** 定时把累计次数回写到各窗口的首条记录（每 15 秒，可由配置调整）。 */
    @Scheduled(fixedDelayString = "${dataark.audit.denied-flush-interval-seconds:15}000")
    public void flush() {
        for (Map.Entry<Key, Window> entry : windows.entrySet()) {
            flushOne(entry.getKey(), entry.getValue());
        }
        reportDropped();
    }

    /** 供测试与关停时强制刷新。 */
    public void flushNow() {
        flush();
    }

    @PreDestroy
    void onShutdown() {
        try {
            flush();
        } catch (RuntimeException e) {
            log.warn("关停时回写越权计数失败：{}", e.getMessage());
        }
    }

    /** 当前跟踪的键数量（测试与监控用）。 */
    public int trackedKeys() {
        return windows.size();
    }

    private void persistFirst(Key key, Window window0) {
        try {
            // 先落一条 count=1：哪怕攻击只来一次，审计里也已经存在证据
            long id = repository.insertReturningId(key.actor(), ACTION, OBJECT_TYPE, key.resource(),
                    AuditLogRepository.FAILED, detail(key.reason(), 1));
            window0.persisted(id, 1);
        } catch (RuntimeException e) {
            // 审计写失败绝不能影响响应：被拒绝的请求已经返回 403，记录失败只记日志
            log.warn("越权审计写入失败（resource={}）：{}", key.resource(), e.getMessage());
        }
    }

    private void flushOne(Key key, Window window0) {
        int count = window0.count();
        long recorded = window0.persistedCount();
        if (window0.persistedId() == 0L || count <= recorded) {
            return;
        }
        try {
            repository.updateDetail(window0.persistedId(), detail(key.reason(), count));
            window0.persisted(window0.persistedId(), count);
        } catch (RuntimeException e) {
            log.warn("越权计数回写失败（resource={}）：{}", key.resource(), e.getMessage());
        }
    }

    private void reportDropped() {
        long total = dropped.get();
        long reported = droppedReported.get();
        if (total > reported && droppedReported.compareAndSet(reported, total)) {
            log.warn("越权审计聚合键已达上限 {}，期间丢弃 {} 次拒绝事件（不影响接口响应）",
                    maxKeys, total - reported);
        }
    }

    private String detail(String reason, int count) {
        return "reason=" + reason + ";count=" + count + ";windowSec=" + window.toSeconds();
    }

    /** 聚合键：同一个人对同一接口的同类拒绝，才算同一件事。 */
    private record Key(String actor, String resource, String reason) {
    }

    /** 一个聚合窗口的状态。 */
    private static final class Window {
        private final Instant startedAt;
        private volatile long persistedId;
        private volatile int persistedCount;
        private int count;

        private Window(Instant startedAt) {
            this.startedAt = startedAt;
            this.count = 1;
        }

        private synchronized void bump() {
            count++;
        }

        private synchronized int count() {
            return count;
        }

        private long persistedId() {
            return persistedId;
        }

        private int persistedCount() {
            return persistedCount;
        }

        private synchronized void persisted(long id, int recordedCount) {
            this.persistedId = id;
            this.persistedCount = recordedCount;
        }

        private boolean expired(Instant now, Duration window) {
            return startedAt.plus(window).isBefore(now);
        }
    }
}
