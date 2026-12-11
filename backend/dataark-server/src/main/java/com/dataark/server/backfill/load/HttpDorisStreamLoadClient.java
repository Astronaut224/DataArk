package com.dataark.server.backfill.load;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Doris Stream Load 的 HTTP 实现。
 *
 * <p><b>协议细节（2026-11-24 对真实 Doris 3.1.4 实测得出，见 ADR-0013）：</b>
 * <ol>
 *   <li>只能用 <b>PUT</b>：POST 会被 FE 拒绝并返回
 *       {@code {"msg":"...Request method 'POST' is not supported"}}；</li>
 *   <li>必须带 {@code Expect: 100-continue} 并**真的等待 100**，否则返回
 *       {@code {"status":"FAILED","msg":"There is no 100-continue header"}}；</li>
 *   <li>FE 通常回 <b>307</b> 把请求转给某个 BE，必须跟随重定向（并重新握手）。</li>
 * </ol>
 *
 * <p>幂等性：同一分片的所有重试复用**同一个 label**。Doris 对已存在的 label 返回
 * {@code Label Already Exists}，这里视作「已写入」，从而避免重试导致重复行。
 *
 * <p>{@code Publish Timeout} 表示数据已导入但尚未可见，同样视为成功。
 */
public class HttpDorisStreamLoadClient implements DorisStreamLoadClient {

    private static final Logger log = LoggerFactory.getLogger(HttpDorisStreamLoadClient.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    /** 最多跟随几次重定向（FE → BE 通常一次）。 */
    private static final int MAX_REDIRECTS = 3;

    private final HttpClient httpClient;

    public HttpDorisStreamLoadClient() {
        this(HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build());
    }

    public HttpDorisStreamLoadClient(HttpClient httpClient) {
        this.httpClient = httpClient;
    }

    @Override
    public LoadResult load(LoadRequest request) {
        RuntimeException last = null;
        for (String fenode : request.fenodes()) {
            try {
                return loadFrom(fenode, request, DorisStreamLoadClient.endpoint(fenode, request.database(), request.table()), 0);
            } catch (RuntimeException e) {
                last = e;
                log.warn("Stream Load 失败，尝试下一个 FE：{} 原因={}", fenode, e.getMessage());
            }
        }
        if (last != null) {
            throw last;
        }
        throw new IllegalStateException("没有可用的 Doris FE 地址");
    }

    private LoadResult loadFrom(String fenode, LoadRequest request, URI endpoint, int redirects) {
        String basic = Base64.getEncoder().encodeToString(
                (request.username() + ":" + request.password()).getBytes(StandardCharsets.UTF_8));

        HttpRequest.Builder builder = HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofSeconds(request.timeoutSeconds()))
                .header("Authorization", "Basic " + basic)
                .header("format", "json")
                .header("strip_outer_array", "true")
                // strict_mode：坏值必须**报错**，不能静默截断/置空
                // （实测：不开时「把 13 位整数写进 DECIMAL(10,2)」也返回 Success，
                //   数据已被悄悄改坏；开了之后无法解析的行会变成 filtered 并让本次导入失败）
                .header("strict_mode", "true")
                .header("label", request.label());
        // sequence 表：**必须在 Stream Load 上指定 sequence 列**，否则 Doris 拒绝整批
        // （2026-12-11 真机：补数与实时都踩过；建表属性只对"sink 自己建表"生效）
        if (request.sequenceColumn() != null && !request.sequenceColumn().isBlank()) {
            builder.header("function_column.sequence_col", request.sequenceColumn().trim());
        }
        HttpRequest httpRequest = builder
                // 必须真的走 100-continue 握手；JDK HttpClient 在设置该头时会等待 100 再发 body
                .expectContinue(true)
                .PUT(HttpRequest.BodyPublishers.ofString(request.jsonRows(), StandardCharsets.UTF_8))
                .build();

        try {
            HttpResponse<String> response = httpClient.send(
                    httpRequest, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

            // FE 会 307 到 BE：跟随一次重新握手
            if (isRedirect(response.statusCode())) {
                String location = response.headers().firstValue("Location").orElse("");
                if (location.isBlank() || redirects >= MAX_REDIRECTS) {
                    throw new IllegalStateException(
                            "Stream Load 重定向异常（HTTP " + response.statusCode() + "，Location=" + location + "）");
                }
                log.debug("Stream Load 跟随重定向 {} -> {}", endpoint, location);
                return loadFrom(fenode, request, URI.create(location), redirects + 1);
            }
            return parse(response.statusCode(), response.body(), request.label());
        } catch (HttpTimeoutException e) {
            // 超时 ≠ 没写入：请求可能已经被 Doris 接收并提交，只是响应没回来。
            // 这种情况必须说清"结果未知"，否则上层/运维会误以为可以当作干净失败处理。
            // 安全性依赖 label 幂等：重试复用同一 label，Doris 会按 label 去重，不会重复写入。
            throw new IllegalStateException("Stream Load 超时（" + request.timeoutSeconds()
                    + " 秒内 FE 未返回结果）：该批次结果**未知**（可能已提交）。"
                    + "重试会复用同一 label（" + request.label() + "），Doris 按 label 去重，不会重复写入", e);
        } catch (IOException e) {
            throw new IllegalStateException("Stream Load 连接失败：" + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Stream Load 被中断", e);
        }
    }

    private static boolean isRedirect(int status) {
        return status == 307 || status == 308 || status == 302 || status == 301;
    }

    /** 解析 Doris 响应；错误信息只保留 Status/Message/ErrorURL，便于排障且不含凭据。 */
    static LoadResult parse(int httpStatus, String body, String label) {
        JsonNode root;
        try {
            root = JSON.readTree(body == null || body.isBlank() ? "{}" : body);
        } catch (IOException e) {
            throw new IllegalStateException("Stream Load 响应不是合法 JSON（HTTP " + httpStatus + "）", e);
        }
        String status = firstText(root, "Status", "status");
        String message = firstText(root, "Message", "msg");
        String errorUrl = firstText(root, "ErrorURL", "errorURL");

        if (status.equalsIgnoreCase("Label Already Exists")) {
            return new LoadResult(0, true, status);
        }
        long filtered = firstLong(root, "NumberFilteredRows", "numberFilteredRows");
        if (status.equalsIgnoreCase("Success") || status.equalsIgnoreCase("Publish Timeout")) {
            // 双保险：即便某些版本/配置下 Status 仍是 Success，只要存在被过滤的行就判失败。
            // 静默丢行比整批失败危险得多（AGENTS.md：禁止忽略 Stream Load 过滤行）。
            if (filtered > 0) {
                throw new IllegalStateException("Stream Load 有 " + filtered
                        + " 行被过滤（数据质量问题，疑似类型/长度/精度不匹配），label=" + label
                        + (message.isBlank() ? "" : "，Message=" + truncate(message)));
            }
            return new LoadResult(firstLong(root, "NumberLoadedRows", "numberLoadedRows"), false, status);
        }

        StringBuilder detail = new StringBuilder("Stream Load 失败（HTTP ")
                .append(httpStatus)
                .append("，label=").append(label)
                .append("，Status=").append(status.isBlank() ? "unknown" : status);
        if (!message.isBlank()) {
            detail.append("，Message=").append(truncate(message));
        }
        if (!errorUrl.isBlank()) {
            detail.append("，ErrorURL=").append(truncate(errorUrl));
        }
        detail.append("）");
        throw new IllegalStateException(detail.toString());
    }

    /** Doris 不同版本/错误路径字段大小写不一致（Status vs status），两个都认。 */
    private static String firstText(JsonNode root, String camel, String lower) {
        String value = root.path(camel).asText("");
        return value.isBlank() ? root.path(lower).asText("") : value;
    }

    private static long firstLong(JsonNode root, String camel, String lower) {
        JsonNode node = root.has(camel) ? root.get(camel) : root.get(lower);
        return node == null ? 0L : node.asLong(0L);
    }

    private static String truncate(String value) {
        return value.length() <= 200 ? value : value.substring(0, 200) + "…";
    }
}
