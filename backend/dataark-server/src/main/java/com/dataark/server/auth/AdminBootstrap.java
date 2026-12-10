package com.dataark.server.auth;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.env.Environment;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * 首次启动建立管理员账号（B12）。
 *
 * <p>密码来源优先级：
 * <ol>
 *   <li>{@code DATAARK_ADMIN_PASSWORD} 环境变量 / {@code dataark.security.admin-password} 配置；</li>
 *   <li>都未设置时**随机生成**，写入元数据库同目录的 {@code initial-admin-password.txt}（尽量 0600），
 *       日志只打印**文件路径**。</li>
 * </ol>
 *
 * <p>为什么随机密码要写文件而不是打印到日志：
 * 日志通常被采集、转发、长期保留，一旦把初始密码打进日志，等于把凭据散播到日志系统里。
 * 写一个权限受限、只出现一次的文件，运维取走并删除即可。
 *
 * <p>已有用户时**不做任何事**（不会覆盖已有管理员密码）。
 */
@Component
public class AdminBootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(AdminBootstrap.class);

    static final String DEFAULT_USERNAME = "admin";
    static final String INITIAL_PASSWORD_FILE = "initial-admin-password.txt";

    private final UserRepository userRepository;
    private final Path storageDirectory;
    private final String configuredPassword;
    private final String configuredUsername;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();

    public AdminBootstrap(UserRepository userRepository, Environment environment) {
        this.userRepository = userRepository;
        this.configuredPassword = firstNonBlank(
                environment.getProperty("dataark.security.admin-password"),
                System.getenv("DATAARK_ADMIN_PASSWORD"));
        this.configuredUsername = firstNonBlank(
                environment.getProperty("dataark.security.admin-username"),
                System.getenv("DATAARK_ADMIN_USERNAME"),
                DEFAULT_USERNAME);
        String sqlitePath = environment.getProperty("dataark.storage.sqlite-path", "./data/dataark.db");
        Path db = Path.of(sqlitePath).toAbsolutePath();
        this.storageDirectory = db.getParent() == null ? Path.of(".") : db.getParent();
    }

    @Override
    public void run(ApplicationArguments args) {
        if (userRepository.count() > 0) {
            return;
        }
        String password = configuredPassword;
        boolean generated = false;
        if (password == null || password.isBlank()) {
            password = generatePassword();
            generated = true;
        }
        Instant now = Instant.now();
        String username = configuredUsername.trim().toLowerCase(java.util.Locale.ROOT);
        // 管理员同样是用户，也不能占用审计保留字（system / anonymous），
        // 否则平台的所有审计归属从第一天起就是可伪造的。
        AuthService.validateUsername(username);
        AuthUser admin = new AuthUser(
                "usr_" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                username, "管理员",
                encoder.encode(password), Role.ADMIN, true, 0, null, null, now, now,
                // 初始管理员**默认不允许免登**：避免身份源侧同名账号直接拿到 ADMIN（方案 §6.6.1）
                false, AuthUser.SOURCE_PASSWORD);
        userRepository.insert(admin);

        if (generated) {
            Path target = storageDirectory.resolve(INITIAL_PASSWORD_FILE);
            try {
                Files.createDirectories(storageDirectory);
                Files.writeString(target, password + System.lineSeparator(), StandardCharsets.UTF_8);
                restrictPermissions(target);
                log.warn("已创建初始管理员账号 {}，随机密码写入 {} —— 请登录后立即修改密码并删除该文件",
                        admin.username(), target);
            } catch (IOException e) {
                // 写不出文件时**不能**把密码打到日志（那正是要避免的事）；
                // 只能明确报错让运维介入，否则管理员将无法登录。
                throw new IllegalStateException(
                        "无法写入初始密码文件 " + target + "：" + e.getMessage()
                                + "；请设置 DATAARK_ADMIN_PASSWORD 后清空用户表重试", e);
            }
        } else {
            log.info("已创建初始管理员账号 {}（密码来自配置）", admin.username());
        }
    }

    private static void restrictPermissions(Path target) {
        try {
            Files.setPosixFilePermissions(target, Set.of(
                    PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        } catch (UnsupportedOperationException | IOException ignored) {
            // Windows 等非 POSIX 文件系统：无法设权限，仅提示（文件位置本身应在受控目录）
            log.warn("当前文件系统不支持 POSIX 权限，请自行限制 {} 的访问权限", target);
        }
    }

    private static String generatePassword() {
        byte[] bytes = new byte[18];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return null;
    }
}
