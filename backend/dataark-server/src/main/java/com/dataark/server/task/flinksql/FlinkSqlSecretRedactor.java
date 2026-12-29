package com.dataark.server.task.flinksql;

import java.util.regex.Pattern;

/**
 * 运行期文本脱敏：SQL 里的口令字面量、JSON 口令字段与常见 {@code password=...} 片段。
 *
 * <p>运行器输出、运行 message、审计与日志都经过这里；版本/预览仍由渲染器固定掩码。
 */
public final class FlinkSqlSecretRedactor {

    private static final Pattern SQL_PASSWORD =
            Pattern.compile("(?i)('password'\\s*=\\s*)'(?:[^']|'')*'");
    private static final Pattern JSON_PASSWORD =
            Pattern.compile("(?i)(\"password\"\\s*:\\s*)\"(?:[^\"\\\\]|\\\\.)*\"");
    private static final Pattern TEXT_PASSWORD =
            Pattern.compile("(?i)(password\\s*[=:]\\s*)([^\\s,;'\"}]+)");

    private FlinkSqlSecretRedactor() {
    }

    public static String redact(String text, String... secrets) {
        if (text == null) {
            return null;
        }
        String result = text;
        if (secrets != null) {
            for (String secret : secrets) {
                if (secret != null && !secret.isEmpty()) {
                    result = result.replace(secret, "******");
                }
            }
        }
        result = SQL_PASSWORD.matcher(result).replaceAll("$1'******'");
        result = JSON_PASSWORD.matcher(result).replaceAll("$1\"******\"");
        result = TEXT_PASSWORD.matcher(result).replaceAll("$1******");
        return result;
    }

    /** 只保留末尾若干字符，避免运行记录/API 消息无限增长。 */
    public static String tail(String text, int max) {
        if (text == null) {
            return "";
        }
        String trimmed = text.trim();
        return trimmed.length() <= max ? trimmed : trimmed.substring(trimmed.length() - max);
    }
}
