package com.dataark.server.auth.sso;

import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.api.ErrorCodes;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * 身份源验票客户端（znws ticket 模式）。
 *
 * <p>协议：{@code POST <verifyUrl>}，头 {@code Authorization: Bearer <PSK>}，体 {@code {"ticket":"..."}}，
 * 期望返回 {@code {"claims":{ "username":"...", "landing_path":"/..." }}}。
 *
 * <p>四个刻意的选择：
 * <ol>
 *   <li><b>整请求 5 秒截止</b>（{@code HttpRequest.timeout}，不是只设连接超时）。只设连接超时的话，
 *       一个慢速滴流的上游能让这次换票拖过前端的 8 秒——结果是「后端已签发会话、浏览器已超时、
 *       票据已被消费」，用户看到失败但会话白丢一张票；</li>
 *   <li><b>不跟随重定向</b>：验票是机器对机器，302 只可能意味着地址配错或中间有劫持，跟着走会把
 *       Bearer PSK 送到意料之外的主机；</li>
 *   <li><b>失败不重试</b>：票据是一次性的，重试必然第二次失败，只会放大对上游客端的压力；</li>
 *   <li><b>日志只记票据前缀</b>：票据 + PSK 是两条凭据，任何一条进日志都等于把它散播进日志系统。</li>
 * </ol>
 */
@Component
public class ZnwsTicketVerifier {

    private static final Logger log = LoggerFactory.getLogger(ZnwsTicketVerifier.class);

    /** 整请求截止时间：必须明显小于前端 axios 的 8 秒超时。 */
    static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);
    /** 建连超时：内网仍然给 2 秒，避免网络黑洞把线程耗在建连上。 */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);

    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    @org.springframework.beans.factory.annotation.Autowired
    public ZnwsTicketVerifier(ObjectMapper objectMapper) {
        this(objectMapper, HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build());
    }

    ZnwsTicketVerifier(ObjectMapper objectMapper, HttpClient httpClient) {
        this.objectMapper = objectMapper;
        this.httpClient = httpClient;
    }

    /**
     * 验票并解析身份。
     *
     * <p>配置按调用传入（而不是构造时注入的常量）：界面改了验票地址/密钥要**立即生效**，不重启。
     *
     * @throws ApiException 401 票据无效；502 上游不可达/异常/无可解析身份
     */
    public ExternalIdentity verify(SsoEffectiveConfig config, String ticket) {
        if (ticket == null || ticket.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, ErrorCodes.SSO_TICKET_MISSING,
                    "缺少登录票据，请从统一登录入口重新进入");
        }
        String endpoint = config.verifyUrl();
        URI uri;
        try {
            uri = URI.create(endpoint);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https")) {
                throw new IllegalArgumentException("scheme");
            }
        } catch (RuntimeException e) {
            // 配置错误不是"票据无效"：运维要能一眼看出是地址写错了
            log.warn("[sso] 验票地址不是合法的 http(s) 绝对地址：{}", endpoint);
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, ErrorCodes.SSO_DISABLED,
                    "统一登录配置有误（验票地址非法），请联系管理员");
        }

        HttpRequest request;
        try {
            request = HttpRequest.newBuilder(uri)
                    .timeout(REQUEST_TIMEOUT)
                    .header("Authorization", "Bearer " + config.sharedSecret())
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            objectMapper.writeValueAsString(new TicketBody(ticket)), StandardCharsets.UTF_8))
                    .build();
        } catch (IOException e) {
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, ErrorCodes.INTERNAL_ERROR,
                    "构造验票请求失败");
        }

        HttpResponse<String> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw upstreamUnavailable(ticket, "验票请求被中断");
        } catch (IOException e) {
            // 超时也走这里（HttpTimeoutException 是 IOException 的子类）
            throw upstreamUnavailable(ticket, e.getClass().getSimpleName() + ": " + e.getMessage());
        }

        int status = response.statusCode();
        if (status == 401 || status == 403) {
            log.warn("[sso] 票据被身份源拒绝 ticket={} status={}", ticketPrefix(ticket), status);
            throw new ApiException(HttpStatus.UNAUTHORIZED, ErrorCodes.SSO_TICKET_INVALID,
                    "登录票据无效或已过期，请从统一登录入口重新进入");
        }
        if (status < 200 || status >= 300) {
            log.warn("[sso] 身份源返回异常 ticket={} status={}", ticketPrefix(ticket), status);
            throw new ApiException(HttpStatus.BAD_GATEWAY, ErrorCodes.SSO_UPSTREAM_UNAVAILABLE,
                    "统一登录服务返回异常，请稍后重试或使用账号密码登录");
        }

        JsonNode payload;
        try {
            payload = objectMapper.readTree(response.body());
        } catch (IOException e) {
            log.warn("[sso] 身份源返回非 JSON ticket={}", ticketPrefix(ticket));
            throw new ApiException(HttpStatus.BAD_GATEWAY, ErrorCodes.SSO_UPSTREAM_UNAVAILABLE,
                    "统一登录服务返回了无法解析的数据，请稍后重试");
        }
        JsonNode claims = payload == null ? null : payload.get("claims");
        if (claims == null || !claims.isObject()) {
            log.warn("[sso] 身份源未返回 claims ticket={}", ticketPrefix(ticket));
            throw new ApiException(HttpStatus.BAD_GATEWAY, ErrorCodes.SSO_UPSTREAM_UNAVAILABLE,
                    "统一登录服务未返回身份信息，请稍后重试");
        }
        JsonNode username = claims.get("username");
        if (username == null || !username.isTextual() || username.asText().isBlank()) {
            log.warn("[sso] claims 缺少 username ticket={}", ticketPrefix(ticket));
            throw new ApiException(HttpStatus.BAD_GATEWAY, ErrorCodes.SSO_UPSTREAM_UNAVAILABLE,
                    "统一登录服务未返回用户名，请稍后重试");
        }
        JsonNode landing = claims.get("landing_path");
        String rawLanding = landing != null && landing.isTextual() ? landing.asText() : null;
        return new ExternalIdentity(username.asText().trim(), rawLanding, claims);
    }

    private ApiException upstreamUnavailable(String ticket, String reason) {
        log.warn("[sso] 身份源不可达 ticket={} 原因={}", ticketPrefix(ticket), reason);
        return new ApiException(HttpStatus.BAD_GATEWAY, ErrorCodes.SSO_UPSTREAM_UNAVAILABLE,
                "统一登录服务暂时不可用，请稍后重试或使用账号密码登录");
    }

    /** 日志里只出现前 8 位。 */
    static String ticketPrefix(String ticket) {
        return ticket.length() <= 8 ? ticket : ticket.substring(0, 8) + "…";
    }

    /**
     * 落地页归一化：只接受站内相对路径。
     *
     * <p>身份断言来自外部系统，`landing_path` 必须当作**不可信输入**：`https://evil`、`//evil`
     * （协议相对）、`/a/../b`（路径穿越）、含控制字符的一律回落默认值。
     * 否则这里就是一个开放重定向——而且是"登录成功后自动跳转"的那种，最有说服力的钓鱼跳板。
     */
    public static String normalizeLandingPath(String raw, String fallback) {
        String safeFallback = fallback == null || fallback.isBlank() ? "/overview" : fallback.trim();
        if (raw == null) {
            return safeFallback;
        }
        String value = raw.trim();
        if (value.isEmpty() || !value.startsWith("/") || value.startsWith("//")) {
            return safeFallback;
        }
        if (value.contains("..") || value.contains("://")) {
            return safeFallback;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\r' || c == '\n' || c == '\t' || c == '\\') {
                return safeFallback;
            }
        }
        return value;
    }

    private record TicketBody(String ticket) {
    }
}
