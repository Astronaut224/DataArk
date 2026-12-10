package com.dataark.server.auth.sso;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;

/**
 * 测试用的假身份源（JDK 自带 {@code com.sun.net.httpserver}，不引第三方依赖）。
 *
 * <p>为什么不用 mock 掉 {@link ZnwsTicketVerifier}：验票的价值恰恰在「真实 HTTP、真实状态码、
 * 真实超时」上。把客户端 mock 掉，401/502/超时这几条分支就变成了"验证自己写的 if"。
 *
 * <p>票据协议（测试专用约定）：
 * <ul>
 *   <li>{@code ok:<username>} → 200，claims 带 username 与 landing_path=/tasks</li>
 *   <li>{@code landing:<username>|<path>} → 200，claims 带指定 landing_path（用于测开放重定向）</li>
 *   <li>{@code nouser} → 200 但 claims 空（测"上游没给身份"）</li>
 *   <li>{@code bad} → 401；{@code boom} → 500；{@code slow} → 睡 6 秒后 200（测我方 5 秒截止）</li>
 * </ul>
 */
public final class FakeIdp implements AutoCloseable {

    private final HttpServer server;
    private final String psk;

    private FakeIdp(HttpServer server, String psk) {
        this.server = server;
        this.psk = psk;
    }

    public static FakeIdp start(String psk) {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            FakeIdp idp = new FakeIdp(server, psk);
            server.createContext("/api/sso/verify", idp::handle);
            server.setExecutor(Executors.newFixedThreadPool(8));
            server.start();
            return idp;
        } catch (IOException e) {
            throw new UncheckedIOException("启动假身份源失败", e);
        }
    }

    public String verifyUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/api/sso/verify";
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                respond(exchange, 404, "{\"detail\":\"not found\"}");
                return;
            }
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (auth == null || !auth.equals("Bearer " + psk)) {
                // 缺 PSK / 错 PSK 一律 401，且不区分原因（避免泄漏"密钥对不对"）
                respond(exchange, 401, "{\"detail\":\"invalid or expired ticket\"}");
                return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String ticket = extractTicket(body);

            if ("bad".equals(ticket)) {
                respond(exchange, 401, "{\"detail\":\"invalid or expired ticket\"}");
                return;
            }
            if ("boom".equals(ticket)) {
                respond(exchange, 500, "{\"detail\":\"internal error\"}");
                return;
            }
            if ("slow".equals(ticket)) {
                sleepQuietly(6000);
                respond(exchange, 200, claims("slow-user", "/tasks"));
                return;
            }
            if ("nouser".equals(ticket)) {
                respond(exchange, 200, "{\"claims\":{}}");
                return;
            }
            if (ticket != null && ticket.startsWith("landing:")) {
                String rest = ticket.substring("landing:".length());
                int sep = rest.indexOf('|');
                String user = sep < 0 ? rest : rest.substring(0, sep);
                String path = sep < 0 ? "" : rest.substring(sep + 1);
                respond(exchange, 200, claims(user, path));
                return;
            }
            if (ticket != null && ticket.startsWith("ok:")) {
                respond(exchange, 200, claims(ticket.substring(3), "/tasks"));
                return;
            }
            respond(exchange, 401, "{\"detail\":\"invalid or expired ticket\"}");
        } finally {
            exchange.close();
        }
    }

    /** 只取 ticket 字段（测试里不引入 JSON 库，做一个够用的提取）。 */
    private static String extractTicket(String body) {
        int key = body.indexOf("\"ticket\"");
        if (key < 0) {
            return null;
        }
        int colon = body.indexOf(':', key);
        if (colon < 0) {
            return null;
        }
        int open = body.indexOf('"', colon + 1);
        if (open < 0) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = open + 1; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c == '\\') {
                i++;
                continue;
            }
            if (c == '"') {
                break;
            }
            sb.append(c);
        }
        return sb.toString();
    }

    private static String claims(String username, String landingPath) {
        return "{\"claims\":{\"username\":\"" + username + "\",\"landing_path\":\"" + landingPath + "\"}}";
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
