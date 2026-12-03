package com.dataark.server.auth;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 内存会话存储（B12）。
 *
 * <p>为什么不用 JWT：JWT 一旦签发，在过期前无法撤销（登出只是客户端删掉 token），
 * 而管理平台必须支持「立刻踢下线」。这里用**不透明随机 token + 服务端会话**，
 * 登出即从内存删除，天然可撤销。
 *
 * <p>为什么不用数据库会话表：平台是单实例，会话重启即失效是可接受的；
 * 把会话放进元数据库会让它变成第二套需要备份、清理、加密的状态（得不偿失）。
 *
 * <p><b>限制（必须知道）</b>：会话在进程内存里，多实例部署时互不可见；
 * 需要水平扩展时必须换成共享存储（如 Redis），登记 DEVELOPMENT-PROGRESS.md 附录 A B37。
 */
@Component
public class SessionStore {

    private static final Logger log = LoggerFactory.getLogger(SessionStore.class);

    /** 会话有效期：默认 12 小时（管理平台，不追求长期免登）。 */
    static final Duration TTL = Duration.ofHours(12);

    /**
     * 过滤器把已校验的会话放进这个请求属性，控制器从这里取
     * （**不信任客户端传入的身份**）。
     *
     * <p>放在会话层而不是某个控制器上：它是过滤器与所有控制器之间的契约，
     * 任一控制器都可以用（B11 的审计查询就是第二个使用方）。
     */
    public static final String REQUEST_ATTRIBUTE = "dataark.session";

    /** 单用户最多保留的并发会话数：防止 token 无限堆积。 */
    private static final int MAX_SESSIONS_PER_USER = 10;

    /** token → 会话。 */
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();

    /**
     * 一次会话。
     *
     * @param token   不透明随机串（只出现在响应与 Authorization 头里）
     * @param expiresAt 到期时间
     */
    public record Session(String token, String userId, String username, Role role,
                          Instant createdAt, Instant expiresAt) {
    }

    public Session create(AuthUser user) {
        purgeExpired();
        // 同一用户会话过多时，先踢掉最早的（避免内存无界增长）
        sessions.values().stream()
                .filter(session -> session.userId().equals(user.id()))
                .sorted(java.util.Comparator.comparing(Session::createdAt))
                .limit(Math.max(0, currentCount(user.id()) - MAX_SESSIONS_PER_USER + 1))
                .toList()
                .forEach(old -> sessions.remove(old.token()));

        Instant now = Instant.now();
        Session session = new Session(
                UUID.randomUUID().toString().replace("-", "")
                        + UUID.randomUUID().toString().replace("-", ""),
                user.id(), user.username(), user.role(), now, now.plus(TTL));
        sessions.put(session.token(), session);
        return session;
    }

    /** 校验 token；过期即视为无效并清掉。 */
    public Optional<Session> resolve(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        Session session = sessions.get(token);
        if (session == null) {
            return Optional.empty();
        }
        if (session.expiresAt().isBefore(Instant.now())) {
            sessions.remove(token);
            return Optional.empty();
        }
        return Optional.of(session);
    }

    /** 登出：删除该 token。返回是否确实删除了一个会话。 */
    public boolean revoke(String token) {
        return token != null && sessions.remove(token) != null;
    }

    /** 用户被停用/改密后，踢掉其全部会话。 */
    public int revokeAllOf(String userId) {
        int before = sessions.size();
        sessions.values().removeIf(session -> session.userId().equals(userId));
        return before - sessions.size();
    }

    /** 过期清理（每次创建会话时顺手做，避免额外调度器）。 */
    void purgeExpired() {
        Instant now = Instant.now();
        int before = sessions.size();
        sessions.values().removeIf(session -> session.expiresAt().isBefore(now));
        int removed = before - sessions.size();
        if (removed > 0) {
            log.debug("清理过期会话 {} 个，当前 {} 个", removed, sessions.size());
        }
    }

    /** 仅测试与运维观察用。 */
    public int size() {
        return sessions.size();
    }

    private long currentCount(String userId) {
        return sessions.values().stream().filter(session -> session.userId().equals(userId)).count();
    }
}
