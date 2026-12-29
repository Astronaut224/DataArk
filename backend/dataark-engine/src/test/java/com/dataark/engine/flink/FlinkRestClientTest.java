package com.dataark.engine.flink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 用 JDK 内置 HttpServer 模拟 Flink REST，验证请求构造（方法/路径/参数）与响应解析。
 */
class FlinkRestClientTest {

    private HttpServer server;
    private FlinkRestClient client;
    private final List<String> calls = new CopyOnWriteArrayList<>();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/jobs/job-1", exchange -> {
            calls.add(exchange.getRequestMethod() + " " + path(exchange));
            if ("PATCH".equals(exchange.getRequestMethod())) {
                respond(exchange, 202, "{}");
            } else {
                respond(exchange, 200, """
                        {"jid":"job-1","name":"demo-sync","state":"RUNNING",
                         "start-time":1700000000000,"end-time":-1}
                        """);
            }
        });
        server.createContext("/jobs/job-1/stop", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            calls.add(exchange.getRequestMethod() + " " + path(exchange) + " body=" + body);
            respond(exchange, 202, "{\"request-id\":\"trigger-1\"}");
        });
        server.createContext("/jobs/overview", exchange -> respond(exchange, 200, """
                {"jobs":[
                  {"jid":"job-1","name":"demo-sync","state":"RUNNING","start-time":1700000000000,"end-time":-1},
                  {"jid":"job-2","name":"old-sync","state":"FINISHED","start-time":1700000000000,"end-time":1700000600000}
                ]}
                """));
        // V0.3.1：checkpoint 状态
        server.createContext("/jobs/" + "b".repeat(32) + "/checkpoints", exchange -> {
            calls.add(exchange.getRequestMethod() + " " + path(exchange));
            respond(exchange, 200, """
                    {"counts":{"restored":1,"total":5,"in_progress":0,"completed":4,"failed":1},
                     "latest":{"completed":{"id":4,"status":"COMPLETED","checkpointed_size":1856,
                        "end_to_end_duration":19,"trigger_timestamp":1796176720120,
                        "external_path":"file:/data/dataark/checkpoints/abc/chk-4"}}}
                    """);
        });
        // 从未成功过：latest 是空对象，Flink 的大小/耗时给 -1
        server.createContext("/jobs/" + "c".repeat(32) + "/checkpoints", exchange -> respond(exchange, 200, """
                {"counts":{"restored":0,"total":1,"in_progress":0,"completed":0,"failed":0},
                 "latest":{"completed":{"id":-1,"checkpointed_size":-1,"end_to_end_duration":-1,
                    "trigger_timestamp":-1}}}
                """));
        server.createContext("/jobs/missing", exchange -> respond(exchange, 404, "{\"errors\":[\"not found\"]}"));
        server.start();
        client = new FlinkRestClient("http://127.0.0.1:" + server.getAddress().getPort() + "/");
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    @DisplayName("查询状态：解析 jid/name/state 与时间戳")
    void readsStatus() {
        JobStatus status = client.status("job-1");

        assertThat(status.jobId()).isEqualTo("job-1");
        assertThat(status.name()).isEqualTo("demo-sync");
        assertThat(status.state()).isEqualTo("RUNNING");
        assertThat(status.startedAt()).isEqualTo(Instant.ofEpochMilli(1700000000000L));
        assertThat(status.endedAt()).isNull();
        assertThat(status.running()).isTrue();
        assertThat(status.finished()).isFalse();
    }

    @Test
    @DisplayName("取消作业使用 PATCH /jobs/{id}?mode=cancel")
    void cancelsJob() {
        client.cancel("job-1");

        assertThat(calls).containsExactly("PATCH /jobs/job-1?mode=cancel");
    }

    @Test
    @DisplayName("停止作业使用 POST /jobs/{id}/stop 并带 drain（Flink 1.20 已移除 ?mode=stop，PATCH 会 404）")
    void stopsJob() {
        client.stop("job-1", "file:///tmp/savepoints", true);

        assertThat(calls).hasSize(1);
        assertThat(calls.get(0))
                .startsWith("POST /jobs/job-1/stop")
                .contains("\"drain\":true")
                .contains("file:///tmp/savepoints");
    }

    @Test
    @DisplayName("默认 stop 只带 drain，不传目录")
    void stopsJobWithDefaults() {
        client.stop("job-1");

        assertThat(calls).hasSize(1);
        assertThat(calls.get(0)).isEqualTo("POST /jobs/job-1/stop body={\"drain\":true}");
    }

    @Test
    @DisplayName("概览返回多个作业并区分终态")
    void listsOverview() {
        List<JobStatus> jobs = client.overview();

        assertThat(jobs).hasSize(2);
        assertThat(jobs.get(0).running()).isTrue();
        assertThat(jobs.get(1).finished()).isTrue();
        assertThat(jobs.get(1).endedAt()).isEqualTo(Instant.ofEpochMilli(1700000600000L));
    }

    @Test
    @DisplayName("非 2xx 抛 EngineException，携带状态码但不回传响应体")
    void mapsHttpError() {
        assertThatThrownBy(() -> client.status("missing"))
                .isInstanceOf(EngineException.class)
                .hasMessageContaining("HTTP 404")
                .hasMessageNotContaining("not found")
                .satisfies(e -> assertThat(((EngineException) e).statusCode()).isEqualTo(404));
    }

    @Test
    @DisplayName("Flink 不可达时给出可读错误（状态码 0）")
    void mapsConnectionError() throws IOException {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        FlinkRestClient unreachable = new FlinkRestClient("http://127.0.0.1:" + closedPort);

        assertThatThrownBy(() -> unreachable.status("job-1"))
                .isInstanceOf(EngineException.class)
                .hasMessageContaining("无法连接 Flink REST")
                .satisfies(e -> assertThat(((EngineException) e).statusCode()).isZero());
    }

    private static String path(HttpExchange exchange) {
        String raw = exchange.getRequestURI().toString();
        return raw;
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @Test
    @DisplayName("保存点失败原因压成一句话：取 Caused by 根因，不带堆栈与 base64")
    void summarizesSavepointFailure() throws Exception {
        // Flink 真实返回的形状：class + 多行 stack-trace + base64 序列化对象
        String stack = String.join("\n",
                "java.util.concurrent.CompletionException: An Exception occurred while triggering the checkpoint.",
                "\tat java.base/java.util.concurrent.CompletableFuture.encodeRelay(Unknown Source)",
                "Caused by: java.io.IOException: Failed to create savepoint directory at file:/data/dataark/savepoints",
                "\tat org.apache.flink.runtime.state.filesystem.AbstractFsCheckpointStorageAccess"
                        + ".initializeLocationForSavepoint(AbstractFsCheckpointStorageAccess.java:191)");
        var failure = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
        failure.put("class", "java.util.concurrent.CompletionException");
        failure.put("stack-trace", stack);
        failure.put("serialized-throwable", "rO0ABXNyAClvcmcuYXBhY2hl...（很长）");

        String summary = FlinkRestClient.summarizeFailure(failure);

        assertThat(summary)
                .as("应取最贴近根因的 Caused by 那一行")
                .contains("Failed to create savepoint directory");
        assertThat(summary)
                .as("不能把堆栈或 base64 塞进列表页那一列")
                .doesNotContain("\tat ")
                .doesNotContain("rO0AB")
                .doesNotContain("{");
        assertThat(summary.length()).as("消息要能在一行里读完").isLessThanOrEqualTo(320);
    }

    @Test
    @DisplayName("作业异常根因：多层 Caused by 取最内层，不把整段栈带出")
    void summarizePicksInnermostCause() {
        String stack = String.join("\n",
                "java.lang.RuntimeException: outer failure",
                "\tat com.example.Outer.call(Outer.java:10)",
                "Caused by: java.io.IOException: middle failure",
                "\tat com.example.Middle.call(Middle.java:20)",
                "Caused by: java.sql.SQLException: Access denied for user 'ark'");

        assertThat(FlinkRestClient.summarize(stack))
                .as("应只保留最后一条 Caused by，运行详情据此展示最内层根因")
                .isEqualTo("Caused by: java.sql.SQLException: Access denied for user 'ark'");
    }


    @Test
    @DisplayName("checkpoint 状态：解析 counts 与 latest.completed，-1 一律转 null")
    void parsesCheckpointStatus() throws Exception {
        CheckpointStatus status = client.jobCheckpoints("b".repeat(32));

        assertThat(status.completed()).isEqualTo(4L);
        assertThat(status.failed()).isEqualTo(1L);
        assertThat(status.restored()).isEqualTo(1L);
        assertThat(status.total()).isEqualTo(5L);
        assertThat(status.lastId()).isEqualTo(4L);
        assertThat(status.lastSizeBytes()).isEqualTo(1856L);
        assertThat(status.lastDurationMs()).isEqualTo(19L);
        assertThat(status.lastCompletedAt()).isEqualTo(Instant.ofEpochMilli(1796176720120L));
        assertThat(status.externalPath()).contains("chk-4");
        assertThat(status.hasCompleted()).isTrue();
    }

    @Test
    @DisplayName("checkpoint 状态：从未成功过时 latest 缺失，大小与耗时必须是 null 而不是 -1")
    void checkpointWithoutSuccessKeepsNulls() throws Exception {
        CheckpointStatus status = client.jobCheckpoints("c".repeat(32));

        assertThat(status.completed()).isZero();
        assertThat(status.lastSizeBytes()).as("Flink 的 -1 不能漏到界面").isNull();
        assertThat(status.lastDurationMs()).isNull();
        assertThat(status.lastId()).isNull();
        assertThat(status.hasCompleted()).isFalse();
        assertThat(status.unhealthy()).as("还没成功过不算异常").isFalse();
    }

    @Test
    @DisplayName("checkpoint 状态：有失败且从未成功 → unhealthy，界面要标红")
    void failingCheckpointsAreUnhealthy() {
        CheckpointStatus status = new CheckpointStatus(
                0L, 3L, 0L, 0L, 3L, null, null, null, null, null, Instant.now());
        assertThat(status.unhealthy()).isTrue();
    }

}
