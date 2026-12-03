package com.dataark.server.common.audit;

import java.util.Locale;
import java.util.Set;

/**
 * 当前操作者（B41）。
 *
 * <p>审计与版本快照都要回答「谁做的」。操作者在 {@link com.dataark.server.auth.AuthFilter}
 * 解析出会话后写入本线程上下文，业务代码无需层层传参即可取到。
 *
 * <p><b>为什么用 ThreadLocal 而不是方法传参</b>：一处设置、多处读取，避免把 actor 参数
 * 穿过十几个 service 签名。代价是隐式状态，因此必须满足两个约束：
 * <ol>
 *   <li><b>失败方向必须是「未知」而不是「记错人」</b>：上下文为空时取 {@link #SYSTEM}。
 *       后台线程（调度器线程池）天然没有值 → 记为 {@code system}，不会把上一个请求的用户
 *       带到定时任务里；</li>
 *   <li><b>必须在 {@code finally} 里清理</b>：Servlet 线程是复用的，
 *       漏清理会让下一个请求「继承」上一个用户。过滤器已用 try/finally 保证。</li>
 * </ol>
 *
 * <p><b>保留字不可伪造</b>：{@code system}（平台后台动作）与 {@code anonymous}
 * （无身份来源，例如鉴权关闭的开发/测试环境）是审计语义的一部分，不能被注册成用户名，
 * 否则任何用户都能把自己的动作伪装成系统动作。用户名校验见
 * {@code AuthService.createUser} 与 {@code AdminBootstrap}。
 *
 * <p><b>后台动作如何追到人</b>：异步完成的记录（如 {@code BACKFILL_FINISH}、
 * {@code RECONCILE_DONE}、{@code TASK_DEQUEUE}）线程上没有身份，只能记 {@code system}。
 * 但这不丢归属：对应的创建动作（{@code BACKFILL_CREATE} / {@code RECONCILE_CREATE} /
 * {@code TASK_QUEUE}）记的是真实用户，且共享同一个 {@code object_id}，按对象 id 关联即可
 * 得到「谁发起 → 何时完成」的完整链路。刻意不在异步线程里伪造发起人。
 */
public final class ActorContext {

    /** 平台后台动作（定时/异步线程，无登录主体）。 */
    public static final String SYSTEM = "system";

    /** 有请求但没有可信身份（仅鉴权关闭时出现）。 */
    public static final String ANONYMOUS = "anonymous";

    /** 保留字：不能作为用户名注册。 */
    private static final Set<String> RESERVED = Set.of(SYSTEM, ANONYMOUS);

    private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

    private ActorContext() {
    }

    /** 当前操作者；无上下文时返回 {@link #SYSTEM}（未知以「平台」表述，绝不猜测某个人）。 */
    public static String current() {
        String actor = CURRENT.get();
        return actor == null || actor.isBlank() ? SYSTEM : actor.trim();
    }

    public static void set(String actor) {
        if (actor == null || actor.isBlank()) {
            CURRENT.remove();
        } else {
            CURRENT.set(actor.trim());
        }
    }

    public static void clear() {
        CURRENT.remove();
    }

    /** 是否为平台保留字（大小写不敏感；用户名统一小写存储）。 */
    public static boolean isReserved(String name) {
        return name != null && RESERVED.contains(name.trim().toLowerCase(Locale.ROOT));
    }

    /**
     * 以指定身份执行一段逻辑，结束后恢复原值。
     *
     * <p>用于「身份在逻辑内部才确定」的场景：登录成功时还没有会话（过滤器只给了
     * {@link #ANONYMOUS}），但这条审计必须记成登录的那个人。
     */
    public static void runAs(String actor, Runnable action) {
        String previous = CURRENT.get();
        set(actor);
        try {
            action.run();
        } finally {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }
}
