package com.dataark.server.auth;

import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.audit.ActorContext;
import com.dataark.server.common.audit.AuditLogRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;

/**
 * 登录鉴权（B12）。
 *
 * <p>安全上的几个硬要求（都有测试）：
 * <ol>
 *   <li><b>不泄漏「用户名是否存在」</b>：用户不存在与密码错误返回**同一条**错误文案，
 *       否则等于给攻击者一个账号枚举接口；</li>
 *   <li><b>失败锁定</b>：连续失败 {@value #MAX_FAILED_ATTEMPTS} 次锁定
 *       {@code LOCK_MINUTES} 分钟，缓解暴力破解；</li>
 *   <li><b>恒定时间比较</b>：由 BCrypt 保证；用户不存在时也做一次哈希校验，
 *       避免用响应时间区分账号是否存在；</li>
 *   <li><b>哈希不外泄</b>：{@link AuthUser.UserView} 里没有 passwordHash 字段，
 *       连 DTO 都不给 —— 比「记得别序列化」更可靠。</li>
 * </ol>
 */
@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    /** 连续失败多少次锁定。 */
    static final int MAX_FAILED_ATTEMPTS = 5;
    /** 锁定时长（分钟）。 */
    static final long LOCK_MINUTES = 15;

    /** 用户不存在时也做一次 BCrypt 校验，让「账号不存在」与「密码错误」耗时接近。 */
    private static final String DUMMY_HASH =
            "$2a$10$N9qo8uLOickgx2ZMRZoMyeIjZAgcfl7p92ldGxad68LJZdL17lhWy";

    private final UserRepository userRepository;
    private final SessionStore sessionStore;
    private final AuditLogRepository auditLogRepository;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();

    public AuthService(UserRepository userRepository, SessionStore sessionStore,
                       AuditLogRepository auditLogRepository) {
        this.userRepository = userRepository;
        this.sessionStore = sessionStore;
        this.auditLogRepository = auditLogRepository;
    }

    /** 登录结果（token 只在登录响应里出现一次）。 */
    public record LoginResult(String token, Instant expiresAt, AuthUser.UserView user) {
    }

    public LoginResult login(String username, String password) {
        String normalized = username == null ? "" : username.trim();
        AuthUser user = userRepository.findByUsername(normalized).orElse(null);

        if (user == null) {
            // 恒定时间：对不存在的账号也跑一次 BCrypt，避免通过响应时间枚举账号
            encoder.matches(password == null ? "" : password, DUMMY_HASH);
            // 账号不存在时**不能**把输入原样记成 actor：用户偶尔会把密码打进用户名框，
            // 那样审计表就成了第二个凭据存放点。actor 保持 anonymous，用户名脱敏进 detail。
            auditLogRepository.recordFailure("LOGIN_FAILED", "user", null, "username=" + mask(normalized));
            throw unauthorized();
        }
        if (!user.enabled()) {
            recordAs(user, () -> auditLogRepository.recordFailure(
                    "LOGIN_FAILED", "user", user.id(), "reason=DISABLED"));
            throw ApiException.forbidden("账号已被停用，请联系管理员");
        }
        Instant now = Instant.now();
        if (user.lockedUntil() != null && user.lockedUntil().isAfter(now)) {
            recordAs(user, () -> auditLogRepository.recordFailure(
                    "LOGIN_FAILED", "user", user.id(), "reason=LOCKED"));
            throw ApiException.forbidden("账号因多次登录失败已被锁定，请 "
                    + minutesLeft(user.lockedUntil(), now) + " 分钟后重试");
        }

        if (!encoder.matches(password == null ? "" : password, user.passwordHash())) {
            int attempts = user.failedAttempts() + 1;
            Instant lockUntil = attempts >= MAX_FAILED_ATTEMPTS ? now.plus(Duration.ofMinutes(LOCK_MINUTES)) : null;
            userRepository.updateLoginFailure(user.id(), attempts, lockUntil, now);
            recordAs(user, () -> auditLogRepository.recordFailure("LOGIN_FAILED", "user", user.id(),
                    "reason=BAD_PASSWORD,attempts=" + attempts));
            throw unauthorized();
        }

        userRepository.updateLoginSuccess(user.id(), now);
        SessionStore.Session session = sessionStore.create(user);
        // 登录成功时还没有会话（过滤器给的是 anonymous），这里必须显式记成登录的那个人，
        // 否则「谁登录了」在审计里永远查不到。
        recordAs(user, () -> auditLogRepository.record(
                "LOGIN_SUCCESS", "user", user.id(), "username=" + mask(user.username())));
        log.info("用户登录成功 username={} role={}", mask(user.username()), user.role());
        return new LoginResult(session.token(), session.expiresAt(), user.toView());
    }

    public void logout(String token) {
        // 先取会话再撤销：撤销后就拿不到身份了，这条审计就会退化成 anonymous
        SessionStore.Session session = sessionStore.resolve(token).orElse(null);
        if (!sessionStore.revoke(token)) {
            return;
        }
        if (session == null) {
            auditLogRepository.recordFailure("LOGOUT", "user", null, "reason=SESSION_NOT_FOUND");
            return;
        }
        ActorContext.runAs(session.username(), () -> auditLogRepository.record(
                "LOGOUT", "user", session.userId(), "sessionRevoked=true"));
    }

    /** 当前登录用户（token 由过滤器校验后传入）。 */
    public AuthUser.UserView me(SessionStore.Session session) {
        AuthUser user = userRepository.findById(session.userId())
                .orElseThrow(() -> ApiException.unauthorized("会话对应的用户已不存在，请重新登录"));
        if (!user.enabled()) {
            sessionStore.revokeAllOf(user.id());
            throw ApiException.unauthorized("账号已被停用，请重新登录");
        }
        return user.toView();
    }

    /** 修改自己的密码：改完踢掉该用户全部会话（含当前），强制重新登录。 */
    public void changePassword(SessionStore.Session session, String oldPassword, String newPassword) {
        AuthUser user = userRepository.findById(session.userId())
                .orElseThrow(() -> ApiException.unauthorized("会话对应的用户已不存在，请重新登录"));
        if (!encoder.matches(oldPassword == null ? "" : oldPassword, user.passwordHash())) {
            auditLogRepository.recordFailure("PASSWORD_CHANGE_FAILED", "user", user.id(),
                    "reason=BAD_OLD_PASSWORD");
            throw ApiException.badRequest("原密码不正确");
        }
        validatePasswordStrength(newPassword);
        userRepository.updatePassword(user.id(), encoder.encode(newPassword), Instant.now());
        int revoked = sessionStore.revokeAllOf(user.id());
        auditLogRepository.record("PASSWORD_CHANGED", "user", user.id(), "revokedSessions=" + revoked);
        log.info("用户修改密码 username={}，已撤销 {} 个会话", mask(user.username()), revoked);
    }

    /** 新建用户（仅 ADMIN，由控制器校验角色）。 */
    public AuthUser.UserView createUser(String username, String displayName, String password, Role role) {
        String normalized = username == null ? "" : username.trim().toLowerCase(Locale.ROOT);
        if (normalized.isBlank()) {
            throw ApiException.badRequest("用户名不能为空");
        }
        validateUsername(normalized);
        if (userRepository.findByUsername(normalized).isPresent()) {
            throw ApiException.conflict("用户名已存在：" + normalized);
        }
        validatePasswordStrength(password);
        Instant now = Instant.now();
        AuthUser user = new AuthUser(
                "usr_" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                normalized, displayName == null || displayName.isBlank() ? normalized : displayName.trim(),
                encoder.encode(password), role, true, 0, null, null, now, now);
        userRepository.insert(user);
        auditLogRepository.record("USER_CREATED", "user", user.id(), "username=" + mask(normalized)
                + ",role=" + role);
        return user.toView();
    }

    public List<AuthUser.UserView> listUsers() {
        return userRepository.findAll().stream().map(AuthUser::toView).toList();
    }

    /**
     * 密码强度：长度 ≥ 8 且不能是常见弱口令。
     *
     * <p>刻意不做「必须含大写/符号」的复杂度规则：那类规则实测促使人们用 `Passw0rd!` 这种可预测组合，
     * 长度 + 弱口令黑名单更有效（NIST SP 800-63B 的建议）。
     */
    static void validatePasswordStrength(String password) {
        if (password == null || password.length() < 8) {
            throw ApiException.badRequest("密码至少 8 位");
        }
        String lower = password.toLowerCase(Locale.ROOT);
        List<String> banned = List.of("password", "12345678", "123456789", "qwerty", "admin123",
                "dataark", "00000000", "88888888");
        for (String weak : banned) {
            if (lower.contains(weak)) {
                throw ApiException.badRequest("密码不能包含常见弱口令片段：" + weak);
            }
        }
    }

    /**
     * 用户名不能占用审计保留字。
     *
     * <p>{@code system} / {@code anonymous} 是审计里「动作来源」的语义标记。若允许注册成用户名，
     * 任何人都能让自己的动作在审计里看起来像平台后台动作 —— 那是可伪造的归属，比没有归属更糟。
     */
    static void validateUsername(String normalized) {
        if (ActorContext.isReserved(normalized)) {
            throw ApiException.badRequest(
                    "用户名不能使用平台保留字（" + ActorContext.SYSTEM + " / " + ActorContext.ANONYMOUS + "）");
        }
    }

    /** 以指定用户的身份写审计（登录流程里会话尚未建立，过滤器给的是 anonymous）。 */
    private void recordAs(AuthUser user, Runnable write) {
        ActorContext.runAs(user.username(), write);
    }

    /** 用户名脱敏：日志与审计里只留首尾字符，避免审计表成为账号清单。 */
    static String mask(String username) {
        if (username == null || username.isBlank()) {
            return "-";
        }
        String value = username.trim();
        if (value.length() <= 2) {
            return value.charAt(0) + "*";
        }
        return value.charAt(0) + "***" + value.charAt(value.length() - 1);
    }

    private static long minutesLeft(Instant until, Instant now) {
        long seconds = Duration.between(now, until).getSeconds();
        return Math.max(1, (seconds + 59) / 60);
    }

    private static ApiException unauthorized() {
        // 统一文案：不区分「用户不存在」与「密码错误」
        return ApiException.unauthorized("用户名或密码不正确");
    }
}
