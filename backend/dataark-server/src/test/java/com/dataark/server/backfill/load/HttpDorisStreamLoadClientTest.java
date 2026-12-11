package com.dataark.server.backfill.load;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Stream Load 客户端测试：用 JDK 内置 HttpServer 模拟 FE/BE。
 *
 * <p>覆盖 2026-11-24 对真实 Doris 实测得出的三条协议约束：
 * 只能用 <b>PUT</b>、必须带 {@code Expect: 100-continue}、FE 会 <b>307</b> 转发到 BE。
 */
class HttpDorisStreamLoadClientTest {

    private HttpServer fe;
    private HttpServer be;
    private HttpDorisStreamLoadClient client;
    private final Map<String, String> lastRequest = new ConcurrentHashMap<>();

    @BeforeEach
    void start() throws IOException {
        // FE：除 redirect 标签外，直接返回结果（模拟单节点/直连场景）
        fe = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fe.createContext("/api/ods/orders/_stream_load", exchange -> handle(exchange, false));
        fe.start();

        // BE：被重定向的目标
        be = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        be.createContext("/api/ods/orders/_stream_load", exchange -> handle(exchange, true));
        be.start();

        client = new HttpDorisStreamLoadClient();
    }

    @AfterEach
    void stop() {
        fe.stop(0);
        be.stop(0);
    }

    private void handle(HttpExchange exchange, boolean isBackend) throws IOException {
        // 读 body 会让 JDK server 完成 100-continue 握手（客户端会等这个）
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String label = String.valueOf(exchange.getRequestHeaders().getFirst("label"));
        lastRequest.put("method", exchange.getRequestMethod());
        lastRequest.put("auth", String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
        lastRequest.put("format", String.valueOf(exchange.getRequestHeaders().getFirst("format")));
        lastRequest.put("label", label);
        lastRequest.put("sequenceColumn",
                String.valueOf(exchange.getRequestHeaders().getFirst("function_column.sequence_col")));
        lastRequest.put("body", body);
        lastRequest.put("expect", String.valueOf(exchange.getRequestHeaders().getFirst("Expect")));

        if (!isBackend && "redirect".equals(label)) {
            // 模拟 FE 把 Stream Load 转给 BE
            exchange.getResponseHeaders().add("Location",
                    "http://127.0.0.1:" + be.getAddress().getPort() + "/api/ods/orders/_stream_load");
            exchange.sendResponseHeaders(307, -1);
            exchange.close();
            return;
        }

        String response = switch (label) {
            case "dup" -> """
                    {"Status":"Label Already Exists","Message":"label exists","NumberLoadedRows":0}
                    """;
            case "slow" -> """
                    {"Status":"Publish Timeout","NumberLoadedRows":7}
                    """;
            case "bad" -> """
                    {"Status":"Fail","Message":"too many filtered rows","ErrorURL":"http://fe/error"}
                    """;
            default -> """
                    {"Status":"Success","NumberLoadedRows":2,"Message":""}
                    """;
        };
        byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private LoadResult load(String label, String json) {
        int port = fe.getAddress().getPort();
        return client.load(new DorisStreamLoadClient.LoadRequest(
                List.of("127.0.0.1:" + port), "ods", "orders", "root", "pwd", label, json, 30));
    }

    @Test
    @DisplayName("用 PUT 提交，带 Basic 认证 + json 格式 + label + Expect: 100-continue")
    void sendsStreamLoadRequestWithPut() {
        LoadResult result = load("job1_shard0", "[{\"id\":1},{\"id\":2}]");

        assertThat(result.success()).isTrue();
        assertThat(result.loadedRows()).isEqualTo(2);
        assertThat(lastRequest.get("method")).as("Doris 只接受 PUT（POST 会被拒）").isEqualTo("PUT");
        assertThat(lastRequest.get("expect")).as("必须走 100-continue 握手").containsIgnoringCase("100-continue");
        assertThat(lastRequest.get("auth")).startsWith("Basic ");
        assertThat(lastRequest.get("format")).isEqualTo("json");
        assertThat(lastRequest.get("label")).isEqualTo("job1_shard0");
        assertThat(lastRequest.get("body")).isEqualTo("[{\"id\":1},{\"id\":2}]");
    }

    @Test
    @DisplayName("FE 返回 307 时跟随到 BE 并成功导入")
    void followsRedirectToBackend() {
        LoadResult result = load("redirect", "[{\"id\":1}]");

        assertThat(result.success()).isTrue();
        assertThat(result.loadedRows()).isEqualTo(2);
        assertThat(lastRequest.get("method")).isEqualTo("PUT");
    }

    @Test
    @DisplayName("Label 已存在：视为成功且写入 0 行（重试不产生重复）")
    void treatsLabelExistsAsSuccess() {
        LoadResult result = load("dup", "[{\"id\":1}]");

        assertThat(result.success()).isTrue();
        assertThat(result.alreadyLoaded()).isTrue();
        assertThat(result.loadedRows()).isZero();
    }

    @Test
    @DisplayName("Publish Timeout：数据已导入但未可见，按成功处理并计入行数")
    void treatsPublishTimeoutAsSuccess() {
        LoadResult result = load("slow", "[{\"id\":1}]");

        assertThat(result.success()).isTrue();
        assertThat(result.loadedRows()).isEqualTo(7);
    }

    @Test
    @DisplayName("Fail：抛出可读错误，包含 Status/Message/ErrorURL 但不含密码")
    void failsWithReadableMessage() {
        assertThatThrownBy(() -> load("bad", "[{\"id\":1}]"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Status=Fail")
                .hasMessageContaining("too many filtered rows")
                .hasMessageContaining("ErrorURL")
                .hasMessageNotContaining("pwd");
    }

    @Test
    @DisplayName("多个 FE：第一个不可达时自动切到下一个")
    void fallsBackToNextFe() {
        int port = fe.getAddress().getPort();
        LoadResult result = client.load(new DorisStreamLoadClient.LoadRequest(
                List.of("127.0.0.1:1", "127.0.0.1:" + port), "ods", "orders", "root", "pwd",
                "job1_shard1", "[{\"id\":3}]", 10));

        assertThat(result.success()).isTrue();
    }

    @Test
    @DisplayName("全部 FE 不可达时抛出连接错误")
    void failsWhenAllFeUnreachable() {
        assertThatThrownBy(() -> client.load(new DorisStreamLoadClient.LoadRequest(
                List.of("127.0.0.1:1"), "ods", "orders", "root", "pwd", "l", "[]", 5)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Stream Load");
    }

    @Test
    @DisplayName("Status=Success 但有过滤行：必须判失败（静默丢行比整批失败更危险）")
    void treatsFilteredRowsAsFailure() {
        String body = """
                {"Status":"Success","Message":"OK","NumberTotalRows":1000,
                 "NumberLoadedRows":999,"NumberFilteredRows":1}
                """;

        assertThatThrownBy(() -> HttpDorisStreamLoadClient.parse(200, body, "lbl"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("被过滤")
                .hasMessageContaining("数据质量");
    }

    @Test
    @DisplayName("Status=Success 且无过滤行：正常返回入库行数")
    void acceptsSuccessWithoutFilteredRows() {
        String body = """
                {"Status":"Success","NumberLoadedRows":500,"NumberFilteredRows":0}
                """;

        LoadResult result = HttpDorisStreamLoadClient.parse(200, body, "lbl");

        assertThat(result.success()).isTrue();
        assertThat(result.loadedRows()).isEqualTo(500);
    }

    /**
     * B65：FE 接了连接却永不回包时，超时必须**真的触发**，且错误信息要说明「结果未知」。
     *
     * <p>为什么专门测这条：2026-11-26 压测时看到补数线程停在 {@code HttpClient.send} 上很久，
     * 当时判断成"超时形同虚设"。实测证明 {@code HttpRequest.timeout} 是生效的（1 秒超时约 1 秒抛出），
     * 真正的问题是**分片执行期间不落进度**（见 BackfillApiTest 的对应用例）。
     * 这条用例把这个结论固定下来：既防超时被改坏，也防"结果未知"这层语义被删掉。
     */
    @Test
    @DisplayName("B65：FE 不回包 → 超时抛出，且明确标注结果未知与 label 幂等")
    void timesOutWhenFeNeverResponds() throws IOException {
        HttpServer silent = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // 用闩而不是 Thread.sleep：用例结束能立刻释放 handler 线程，
        // 否则 surefire 要陪着它睡满 30 秒（实测整类从 8s 涨到 30s）
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        silent.createContext("/api/ods/orders/_stream_load", exchange -> {
            try {
                // 不读 body、不回包：模拟 FE 卡死（真实故障现场）
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        silent.start();
        try {
            String fenode = "127.0.0.1:" + silent.getAddress().getPort();
            long started = System.currentTimeMillis();
            assertThatThrownBy(() -> client.load(new DorisStreamLoadClient.LoadRequest(
                    List.of(fenode), "ods", "orders", "root", "pwd", "lbl_timeout",
                    "[{\"id\":1}]", 1)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("超时")
                    .hasMessageContaining("未知")
                    .hasMessageContaining("lbl_timeout");
            long elapsed = System.currentTimeMillis() - started;
            // 1 秒超时不该拖成几十秒（留足 JIT/CI 抖动余量）
            assertThat(elapsed).as("超时应在数秒内生效").isLessThan(15_000);
        } finally {
            release.countDown();
            silent.stop(0);
        }
    }

    @Test
    @DisplayName("sequence 表：必须带 function_column.sequence_col，否则 Doris 拒绝整批（2026-12-11 真机实测）")
    void sendsSequenceColumnHeader() {
        LoadResult result = client.load(new DorisStreamLoadClient.LoadRequest(
                List.of("127.0.0.1:" + fe.getAddress().getPort()), "ods", "orders",
                "root", "pwd", "dataark_bf_seq_1", "[{\"id\":1}]", 30, "ver"));

        assertThat(result.success()).isTrue();
        assertThat(lastRequest.get("sequenceColumn"))
                .as("预建表上 Doris 只认 Stream Load 的 sequence 属性")
                .isEqualTo("ver");
    }

    @Test
    @DisplayName("非 sequence 表：不带该头（保持原行为，避免影响既有任务）")
    void omitsSequenceColumnHeaderWhenAbsent() {
        client.load(new DorisStreamLoadClient.LoadRequest(
                List.of("127.0.0.1:" + fe.getAddress().getPort()), "ods", "orders",
                "root", "pwd", "dataark_bf_seq_0", "[{\"id\":1}]", 30));

        // getFirst 返回 null → String.valueOf 得到 "null"
        assertThat(lastRequest.get("sequenceColumn")).isEqualTo("null");
    }
}
