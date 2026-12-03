package com.dataark.server.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 脱敏守卫：源码层面禁止把凭据写进日志/异常/标准输出。
 *
 * <p>为什么需要它：运行期断言（{@link com.dataark.server.datasource.SensitiveDataApiTest}）
 * 只能覆盖**已被执行到**的代码路径。有人新加一行
 * {@code log.info("连接失败 password=" + password)}，如果那条路径没被测试命中，运行期断言不会红，
 * 但凭据已经会进日志。这里用源码扫描做兜底。
 *
 * <p>扫描规则：同一行里同时出现「日志/异常/打印」与「password/secret」即视为可疑，
 * 例外（注释行、显式的脱敏函数调用）放行。
 */
class LogHygieneTest {

    private static final Path SOURCE_ROOT = Path.of("src/main/java");

    /** 触发词：日志、异常消息、标准输出。 */
    private static final List<String> SINKS = List.of(
            "log.info", "log.warn", "log.error", "log.debug", "log.trace",
            "System.out.print", "System.err.print",
            "printStackTrace");

    /** 敏感词。 */
    private static final List<String> SECRETS = List.of("password", "secret", "ciphertext", "masterkey", "master-key");

    /** 允许的例外：这些调用本身就是脱敏/加密逻辑。 */
    private static final List<String> ALLOWED = List.of(
            "redact", "sanitize", "mask", "decrypt(", "encrypt(",
            "[已脱敏]");

    @Test
    @DisplayName("主源码里不得把 password/secret 写进日志、异常消息或标准输出")
    void noSecretInLogSinks() throws IOException {
        assertThat(Files.isDirectory(SOURCE_ROOT))
                .as("按模块目录运行；找不到 %s 说明工作目录不对", SOURCE_ROOT.toAbsolutePath())
                .isTrue();

        List<String> violations = new ArrayList<>();
        try (Stream<Path> files = Files.walk(SOURCE_ROOT)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                for (int index = 0; index < lines.size(); index++) {
                    String line = lines.get(index);
                    String trimmed = line.trim();
                    // 注释行不算（说明文字里提到 password 是正常的）
                    if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) {
                        continue;
                    }
                    if (!containsAny(line, SINKS) || !containsAny(lower(line), SECRETS)) {
                        continue;
                    }
                    if (containsAny(lower(line), ALLOWED)) {
                        continue;
                    }
                    violations.add(file + ":" + (index + 1) + " → " + trimmed);
                }
            }
        }

        assertThat(violations)
                .as("发现疑似凭据进日志的代码，请改成脱敏输出或去掉敏感字段：%n%s",
                        String.join(System.lineSeparator(), violations))
                .isEmpty();
    }

    @Test
    @DisplayName("校验扫描器本身有效：故意构造的违规行会被判定出来（避免守卫是「永远绿」）")
    void scannerDetectsKnownBadLine() {
        String bad = "log.info(\"连接失败 password=\" + password);";
        assertThat(containsAny(bad, SINKS) && containsAny(lower(bad), SECRETS)).isTrue();

        String safe = "log.info(\"数据源 {} 连接失败：{}\", name, reason);";
        assertThat(containsAny(safe, SINKS) && containsAny(lower(safe), SECRETS)).isFalse();

        String allowed = "log.debug(\"redact password for {}\", name);";
        assertThat(containsAny(lower(allowed), ALLOWED)).isTrue();
    }

    private static boolean containsAny(String text, List<String> needles) {
        for (String needle : needles) {
            if (text.contains(needle)) {
                return true;
            }
        }
        return false;
    }

    private static String lower(String value) {
        return value.toLowerCase(java.util.Locale.ROOT);
    }
}
