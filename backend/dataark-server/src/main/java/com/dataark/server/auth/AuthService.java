package com.dataark.server.auth;

import com.dataark.server.auth.dto.UpdateUserRequest;
import com.dataark.server.auth.sso.ExternalIdentity;
import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.api.ErrorCodes;
import com.dataark.server.common.audit.ActorContext;
import com.dataark.server.common.audit.AuditLogRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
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

    /**
     * 统一登录自动建号允许的用户名格式：2–32 位小写字母/数字/`._-`。
     *
     * <p>比账号密码注册路径更严，因为这里的用户名**不是本人选的**，而是从外部系统带过来的；
     * 收紧格式可以避免把奇怪字符（空格、引号、全角、emoji）写进审计与日志。
     */
    static final java.util.regex.Pattern SSO_USERNAME_PATTERN =
            java.util.regex.Pattern.compile("^[a-z0-9_.-]{2,32}$");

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

    /**
     * 统一登录（SSO）：身份源已认定「这个人是谁」，这里只解决「他在本系统是哪个账号」。
     *
     * <p>核心规则（顺序不能乱，见 docs/SSO-INTEGRATION-PLAN.md §6.6.1）：
     * <ol>
     *   <li>命中本地账号 → <b>必须</b>已放行统一登录，否则 403。这是防"两台系统用户名撞名 =
     *       权限泄漏"的唯一闸门；</li>
     *   <li>未命中 → 允许自动建号时只建 <b>VIEWER</b>（只读）、来源标记 sso、并同时放行自己；</li>
     *   <li>无论哪条路径，会话一律走 {@link SessionStore#create}，与账号密码登录同构。</li>
     * </ol>
     *
     * <p><b>绝不</b>因为身份源说"我是 admin"就把本地 admin 交出去——身份源与本地是两套命名空间。
     *
     * @param autoProvision 本地无账号时是否自动建只读账号
     * @return 与账号密码登录完全同构的登录结果
     */
    public LoginResult loginBySso(ExternalIdentity identity, boolean autoProvision) {
        String normalized = identity.username() == null
                ? "" : identity.username().trim().toLowerCase(Locale.ROOT);
        if (normalized.isEmpty()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, ErrorCodes.SSO_USERNAME_INVALID,
                    "统一登录未返回用户名，请联系管理员");
        }

        AuthUser existing = userRepository.findByUsernameIgnoreCase(normalized).orElse(null);
        if (existing != null) {
            return issueSessionForSso(existing, "existing");
        }

        if (!autoProvision) {
            // 没有可信身份可归属：记成 anonymous，用户名脱敏进 detail（与 LOGIN_FAILED 一致）
            auditLogRepository.recordFailure("SSO_LOGIN_FAILED", "user", null,
                    "reason=NOT_PROVISIONED,username=" + mask(normalized));
            throw new ApiException(HttpStatus.FORBIDDEN, ErrorCodes.SSO_USER_NOT_PROVISIONED,
                    "本系统还没有你的账号，请联系管理员开通，或使用账号密码登录");
        }

        // 自动建号：用户名必须过本系统的规则（含审计保留字）
        try {
            validateUsername(normalized);
        } catch (ApiException e) {
            // validateUsername 抛的是 400（请求格式），但对 SSO 来说这是"身份不符合本系统规则"→ 403
            auditLogRepository.recordFailure("SSO_LOGIN_FAILED", "user", null,
                    "reason=USERNAME_INVALID,username=" + mask(normalized));
            throw new ApiException(HttpStatus.FORBIDDEN, ErrorCodes.SSO_USERNAME_INVALID,
                    "统一登录返回的用户名不符合本系统规则，请联系管理员");
        }
        if (!SSO_USERNAME_PATTERN.matcher(normalized).matches()) {
            auditLogRepository.recordFailure("SSO_LOGIN_FAILED", "user", null,
                    "reason=USERNAME_PATTERN,username=" + mask(normalized));
            throw new ApiException(HttpStatus.FORBIDDEN, ErrorCodes.SSO_USERNAME_INVALID,
                    "统一登录返回的用户名不符合本系统规则（2–32 位字母/数字/._-），请联系管理员");
        }

        Instant now = Instant.now();
        AuthUser created = new AuthUser(
                "usr_" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                normalized, normalized,
                // 自动建号不设可登录密码：随机 64 位 hex 后立即丢弃，该账号只能从统一登录进入
                encoder.encode(java.util.UUID.randomUUID().toString().replace("-", "")
                        + java.util.UUID.randomUUID().toString().replace("-", "")),
                Role.VIEWER, true, 0, null, null, now, now,
                // 自己放行自己：否则"自动建完又被白名单挡住"，逻辑自相矛盾
                true, AuthUser.SOURCE_SSO);
        try {
            userRepository.insert(created);
            log.info("统一登录自动建号 username={} role=VIEWER", mask(normalized));
        } catch (DuplicateKeyException e) {
            // 两个人在同一瞬间首登：另一个人已经建好了，按"已存在"继续（幂等），
            // 但仍然要过白名单，不能因为并发就跳过闸门
            AuthUser raced = userRepository.findByUsernameIgnoreCase(normalized).orElse(null);
            if (raced == null) {
                auditLogRepository.recordFailure("SSO_LOGIN_FAILED", "user", null,
                        "reason=USERNAME_CONFLICT,username=" + mask(normalized));
                throw new ApiException(HttpStatus.CONFLICT, ErrorCodes.SSO_USERNAME_CONFLICT,
                        "账号创建冲突，请重试；若持续出现请联系管理员");
            }
            return issueSessionForSso(raced, "existing");
        }
        return issueSessionForSso(created, "provisioned");
    }

    /** SSO 路径统一的「放行检查 → 签会话 → 审计」。 */
    private LoginResult issueSessionForSso(AuthUser user, String path) {
        if (!user.enabled()) {
            recordAs(user, () -> auditLogRepository.recordFailure("SSO_LOGIN_FAILED", "user", user.id(),
                    "reason=DISABLED"));
            throw new ApiException(HttpStatus.FORBIDDEN, ErrorCodes.SSO_USER_DISABLED,
                    "账号已被停用，请联系管理员");
        }
        if (!user.ssoLoginAllowed()) {
            // 这条是白名单闸门：账号存在、密码登录可用，但**没有**被授权用免登进来
            recordAs(user, () -> auditLogRepository.recordFailure("SSO_LOGIN_FAILED", "user", user.id(),
                    "reason=NOT_ALLOWED"));
            throw new ApiException(HttpStatus.FORBIDDEN, ErrorCodes.SSO_LOGIN_NOT_ALLOWED,
                    "该账号未开通统一登录，请使用账号密码登录，或联系管理员开通");
        }
        userRepository.updateLoginSuccess(user.id(), Instant.now());
        SessionStore.Session session = sessionStore.create(user);
        recordAs(user, () -> auditLogRepository.record("SSO_LOGIN_SUCCESS", "user", user.id(),
                "username=" + mask(user.username()) + ",role=" + user.role() + ",path=" + path));
        log.info("统一登录成功 username={} role={} path={}", mask(user.username()), user.role(), path);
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
                encoder.encode(password), role, true, 0, null, null, now, now,
                // 新建账号默认不允许免登：放行是显式动作（用户管理页勾选）
                false, AuthUser.SOURCE_PASSWORD);
        userRepository.insert(user);
        auditLogRepository.record("USER_CREATED", "user", user.id(), "username=" + mask(normalized)
                + ",role=" + role);
        return user.toView();
    }

    public List<AuthUser.UserView> listUsers() {
        return userRepository.findAll().stream().map(AuthUser::toView).toList();
    }

    /**
     * 用户管理（ADMIN）：改显示名 / 角色 / 启停 / 统一登录放行。
     *
     * <p>PATCH 语义：只改传进来的字段，null 表示不动（所以 DTO 用包装类型）。
     *
     * <p><b>最后一个管理员护栏</b>：停用或降级某个 ADMIN 之前，先数一下"除他之外还有几个可用 ADMIN"，
     * 为 0 就拒绝。否则一个误操作会让系统再也没人能管理用户——会话在进程内存里，
     * 重启也不会自动长出一个管理员，只能去改库。
     */
    public AuthUser.UserView updateUser(String id, UpdateUserRequest patch, SessionStore.Session actor) {
        AuthUser current = userRepository.findById(id)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, ErrorCodes.USER_NOT_FOUND,
                        "用户不存在：" + id));

        String displayName = patch.displayName() == null ? current.displayName() : patch.displayName().trim();
        if (displayName.isEmpty()) {
            throw ApiException.badRequest("显示名不能为空");
        }
        Role role = current.role();
        if (patch.role() != null) {
            try {
                role = Role.valueOf(patch.role().trim().toUpperCase(Locale.ROOT));
            } catch (RuntimeException e) {
                throw ApiException.badRequest("角色只支持 ADMIN / OPERATOR / VIEWER");
            }
        }
        boolean enabled = patch.enabled() == null ? current.enabled() : patch.enabled();
        boolean ssoLoginAllowed = patch.ssoLoginAllowed() == null
                ? current.ssoLoginAllowed() : patch.ssoLoginAllowed();

        boolean dropsAdmin = current.role() == Role.ADMIN && (role != Role.ADMIN || !enabled);
        if (dropsAdmin && userRepository.countOtherEnabledAdmins(id) == 0) {
            throw new ApiException(HttpStatus.CONFLICT, ErrorCodes.LAST_ADMIN_PROTECTED,
                    "不能停用或降级最后一个可用的管理员，请先指定另一位管理员");
        }

        Instant now = Instant.now();
        boolean changed = !displayName.equals(current.displayName())
                || role != current.role()
                || enabled != current.enabled()
                || ssoLoginAllowed != current.ssoLoginAllowed();
        if (!changed) {
            return current.toView();
        }

        userRepository.updateProfile(id, displayName, role, enabled, ssoLoginAllowed, now);

        // 停用要**立即**踢下线，而不是等 12 小时会话自然过期
        if (current.enabled() && !enabled) {
            int revoked = sessionStore.revokeAllOf(id);
            log.info("用户被停用 username={}，撤销会话 {} 个", mask(current.username()), revoked);
        }
        // 逐项审计：谁把谁能写数据的开关拨了，必须能回答
        if (role != current.role()) {
            auditLogRepository.record("USER_ROLE_CHANGED", "user", id,
                    "username=" + mask(current.username()) + ",from=" + current.role() + ",to=" + role);
        }
        if (enabled != current.enabled()) {
            auditLogRepository.record("USER_ENABLED_CHANGED", "user", id,
                    "username=" + mask(current.username()) + ",from=" + current.enabled() + ",to=" + enabled);
        }
        if (ssoLoginAllowed != current.ssoLoginAllowed()) {
            auditLogRepository.record("SSO_LOGIN_ALLOWED_CHANGED", "user", id,
                    "username=" + mask(current.username())
                            + ",from=" + current.ssoLoginAllowed() + ",to=" + ssoLoginAllowed);
        }
        if (!displayName.equals(current.displayName())) {
            auditLogRepository.record("USER_DISPLAY_NAME_CHANGED", "user", id,
                    "username=" + mask(current.username()));
        }
        return userRepository.findById(id).orElse(current).toView();
    }

    /**
     * 管理员重置他人密码（ADMIN）：不需要原密码，成功后踢掉该用户全部会话。
     *
     * <p>为什么必须踢会话：重置密码的常见动机就是"原密码可能泄露"，不踢等于没处理。
     */
    public void resetPassword(String id, String newPassword, SessionStore.Session actor) {
        AuthUser target = userRepository.findById(id)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, ErrorCodes.USER_NOT_FOUND,
                        "用户不存在：" + id));
        validatePasswordStrength(newPassword);
        userRepository.updatePassword(id, encoder.encode(newPassword), Instant.now());
        int revoked = sessionStore.revokeAllOf(id);
        auditLogRepository.record("USER_PASSWORD_RESET", "user", id,
                "username=" + mask(target.username()) + ",revokedSessions=" + revoked);
        log.info("管理员重置了用户密码 username={}，已撤销 {} 个会话", mask(target.username()), revoked);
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
