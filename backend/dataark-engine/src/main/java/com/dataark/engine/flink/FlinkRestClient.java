package com.dataark.engine.flink;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Flink REST 客户端：查询作业状态、取消/停止作业、列出作业概览。
 *
 * <p>只调用 Flink 官方 REST 接口；**不通过 REST 提交 YAML**（Flink 不能把 YAML 当 JAR 提交，
 * 提交必须走 Flink CDC CLI，见 {@link com.dataark.engine.pipeline.FlinkCdcCli}）。
 *
 * <p>Flink 1.20 实测要点：
 * <ul>
 *   <li>取消：{@code PATCH /jobs/{id}?mode=cancel}；</li>
 *   <li>优雅停止：<b>POST</b> {@code /jobs/{id}/stop}（body 可带 {@code drain} / {@code targetDirectory}）。
 *       {@code ?mode=stop} 在 1.20 已被移除；改用 PATCH 该路径会 404，必须用 POST。</li>
 * </ul>
 */
public class FlinkRestClient {

    private final URI baseUri;
    private final HttpClient httpClient;
    private final Duration timeout;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public FlinkRestClient(String baseUrl) {
        this(baseUrl, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
                Duration.ofSeconds(10));
    }

    public FlinkRestClient(String baseUrl, HttpClient httpClient, Duration timeout) {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalArgumentException("Flink REST 地址不能为空");
        }
        String normalized = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.baseUri = URI.create(normalized);
        this.httpClient = httpClient;
        this.timeout = timeout;
    }

    public JobStatus status(String jobId) {
        JsonNode body = send(request(uri("/jobs/" + encode(jobId))).GET().build(), "查询作业状态");
        return new JobStatus(
                body.path("jid").asText(jobId),
                body.path("name").asText(""),
                body.path("state").asText("UNKNOWN"),
                instantOrNull(body.path("start-time")),
                instantOrNull(body.path("end-time")));
    }

    /**
     * 采集作业指标（V0.3.0 运行总览的真实数据来源）。
     *
     * <p>为什么分两次请求：Flink 的**作业级** metrics 只有 checkpoint/重启这类信息
     * （实测 `/jobs/{id}/metrics` 只暴露 23 个 id，没有任何行数字段），
     * 行数在**算子 subtask** 上，必须先取 `/jobs/{id}` 的 vertices，再对首/末顶点查
     * `/subtasks/metrics?get=numRecordsIn,numRecordsOut`。
     *
     * <p>口径（与 docs/metrics/overview-metrics.md 一致，界面要写清楚）：
     * <ul>
     *   <li>{@code sourceReads}：**第一个**顶点的 {@code numRecordsOut} 之和
     *       —— 即 Flink CDC Source 读到的变更事件数；</li>
     *   <li>{@code sinkWrites}：**最后一个**顶点的 {@code numRecordsIn} 之和
     *       —— 即进入 Sink 算子的事件数（不等于 Doris 落库成功数）；</li>
     *   <li>都是作业自启动以来的**累计值**，不是窗口内增量。</li>
     * </ul>
     *
     * <p>取不到就返回 {@code null} 字段，由上层决定显示"未接入"，绝不填 0。
     */
    /**
     * JobManager 的 Metaspace 用量（S1 专项：防止新提交把正在跑的作业一起拖崩）。
     *
     * <p>为什么单独查 JM 而不是复用 {@link #jobMetrics}：作业级指标拿不到 JM 进程的堆外元空间，
     * 而 S1 的泄漏就在 JM 里（每提交一次残留一个用户代码类加载器，约 +18MB 且 GC 回收不掉）。
     *
     * <p>返回 {@code null} 表示这次没取到（引擎未配置、REST 不暴露该指标）——
     * 调用方必须按"不评估"处理，而不是当成 0 或当成充足。
     *
     * @see <a href="docs/S1-METASPACE-ANALYSIS.md">S1 专项分析</a>
     */
    public MetaspaceUsage jobManagerMetaspace() {
        try {
            JsonNode body = send(request(uri("/jobmanager/metrics?get="
                    + "Status.JVM.Memory.Metaspace.Used,Status.JVM.Memory.Metaspace.Max"))
                    .GET().build(), "查询 JobManager Metaspace");
            long used = -1;
            long max = -1;
            if (body.isArray()) {
                for (JsonNode item : body) {
                    String id = item.path("id").asText("");
                    String value = item.path("value").asText("");
                    if (value.isBlank()) {
                        continue;
                    }
                    if (id.endsWith("Metaspace.Used")) {
                        used = Long.parseLong(value.trim());
                    } else if (id.endsWith("Metaspace.Max")) {
                        max = Long.parseLong(value.trim());
                    }
                }
            }
            if (used < 0 || max <= 0) {
                return null;
            }
            return new MetaspaceUsage(used, max);
        } catch (RuntimeException e) {
            // 本类刻意不依赖日志框架（纯 REST 客户端）；"取不到"的语义由返回值表达，
            // 上层按"不评估"处理即可，不要在这里吞成 0。
            return null;
        }
    }

    /**
     * JM Metaspace 用量。
     *
     * @param usedBytes 已用
     * @param maxBytes  上限（JVM 的 -XX:MaxMetaspaceSize 或容器限制）
     */
    public record MetaspaceUsage(long usedBytes, long maxBytes) {
        /** 剩余可用（字节）；可能为负（已超过 Max 时 JVM 已经在抛 OOM）。 */
        public long headroomBytes() {
            return maxBytes - usedBytes;
        }
    }

    public JobMetrics jobMetrics(String jobId) {
        JsonNode job = send(request(uri("/jobs/" + encode(jobId))).GET().build(), "查询作业拓扑");
        JsonNode vertices = job.path("vertices");
        Long sourceReads = null;
        Long sinkWrites = null;
        Long cdcLagMs = null;
        Long backpressureMs = null;
        if (vertices.isArray() && vertices.size() > 0) {
            String first = vertices.get(0).path("id").asText("");
            String last = vertices.get(vertices.size() - 1).path("id").asText("");
            sourceReads = vertexSum(jobId, first, "numRecordsOut");
            sinkWrites = vertexSum(jobId, last, "numRecordsIn");
            cdcLagMs = sourceCdcLag(jobId, first);
            backpressureMs = sourceBackpressure(jobId, first);
        }

        JsonNode metrics = send(
                request(uri("/jobs/" + encode(jobId)
                        + "/metrics?get=numberOfCompletedCheckpoints,numberOfFailedCheckpoints,"
                        + "numRestarts,lastCheckpointSize,lastCheckpointDuration,uptime"))
                        .GET().build(),
                "查询作业指标");
        return new JobMetrics(
                sourceReads,
                sinkWrites,
                metricLong(metrics, "numberOfCompletedCheckpoints"),
                metricLong(metrics, "numberOfFailedCheckpoints"),
                metricLong(metrics, "numRestarts"),
                metricLong(metrics, "lastCheckpointSize"),
                metricLong(metrics, "uptime"),
                cdcLagMs,
                // Flink 用 -1 表示"没有值"（例如还没跑完过 checkpoint），必须转 null，
                // 否则界面会显示 -1 毫秒这种无意义数字
                nonNegative(metricLong(metrics, "lastCheckpointDuration")),
                backpressureMs,
                java.time.Instant.now());
    }

    /**
     * 读源算子的 CDC 延迟（毫秒）。
     *
     * <p>为什么先列全部指标再按后缀匹配：Flink 的指标 id 前缀是算子名
     * （实测 {@code Source__Flink_CDC_Event_Source__mysql.currentFetchEventTimeLag}），
     * 而算子名由 pipeline 里的 source 名拼成，写死前缀换个任务就取不到。
     *
     * <p>为什么取 max：延迟是"最慢 subtask"决定的，avg 会把一次卡顿稀释掉。
     *
     * <p>{@code currentFetchEventTimeLag} = 当前时间 - 最近收到的 binlog 事件时间，
     * 是 CDC 链路上最贴近"同步滞后"的口径；拿不到就返回 null（显示未接入），不猜。
     */
    private Long sourceCdcLag(String jobId, String vertexId) {
        if (vertexId == null || vertexId.isBlank()) {
            return null;
        }
        JsonNode all = send(
                request(uri("/jobs/" + encode(jobId) + "/vertices/" + encode(vertexId) + "/subtasks/metrics"))
                        .GET().build(),
                "查询算子指标清单");
        if (all == null || !all.isArray()) {
            return null;
        }
        String lagMetric = null;
        for (JsonNode item : all) {
            String id = item.path("id").asText("");
            if (id.endsWith("currentFetchEventTimeLag")) {
                lagMetric = id;
                break;
            }
        }
        if (lagMetric == null) {
            return null;
        }
        JsonNode values = send(
                request(uri("/jobs/" + encode(jobId) + "/vertices/" + encode(vertexId)
                        + "/subtasks/metrics?get=" + encode(lagMetric)))
                        .GET().build(),
                "查询 CDC 延迟");
        if (values == null || !values.isArray() || values.isEmpty()) {
            return null;
        }
        long max = -1;
        for (JsonNode item : values) {
            JsonNode value = item.path("max");
            if (!value.isMissingNode() && !value.isNull()) {
                max = Math.max(max, value.asLong());
            }
        }
        return max < 0 ? null : max;
    }

    /**
     * 读源算子的软背压时长（毫秒），取各 subtask 最大值。
     *
     * <p>{@code maxSoftBackPressureTimeMs} = 该 subtask 最近一次采样窗口内处于软背压的毫秒数。
     * 0 是**有效值**（当前没有背压），不能当"没采到"处理。
     */
    private Long sourceBackpressure(String jobId, String vertexId) {
        if (vertexId == null || vertexId.isBlank()) {
            return null;
        }
        JsonNode values = send(
                request(uri("/jobs/" + encode(jobId) + "/vertices/" + encode(vertexId)
                        + "/subtasks/metrics?get=maxSoftBackPressureTimeMs"))
                        .GET().build(),
                "查询背压指标");
        if (values == null || !values.isArray() || values.isEmpty()) {
            return null;
        }
        long max = -1;
        for (JsonNode item : values) {
            JsonNode value = item.path("max");
            if (!value.isMissingNode() && !value.isNull()) {
                max = Math.max(max, value.asLong());
            }
        }
        return max < 0 ? null : max;
    }

    /** Flink 的 -1 哨兵值统一视作"没有数据"。 */
    private static Long nonNegative(Long value) {
        return value == null || value < 0 ? null : value;
    }

    /**
     * 查询作业的 checkpoint 状态（V0.3.1）：{@code GET /jobs/:id/checkpoints}。
     *
     * <p>用它而不是 {@code /jobs/:id/metrics}：后者在作业刚启动/刚恢复时
     * {@code numberOfCompletedCheckpoints} 会给出 0、{@code lastCheckpointSize} 给 -1，
     * 与真实情况对不上（实测 Flink 1.20.1）。checkpoint 协调器的视角才可信。
     *
     * <p>作业不存在时 REST 返回 404，由 {@link #send} 抛 {@code EngineException(404)}，
     * 上层据此判断"作业已被 Flink 遗忘"。
     */
    /**
     * 作业异常根因：{@code GET /jobs/:id/exceptions}。
     *
     * <p>为什么需要它：作业崩溃重启时平台只看到 {@code RESTARTING}，真正原因（权限不足、
     * 表不存在、时区不匹配……）只在 Flink 的异常栈里。现场 2026-12-03 就是这样：
     * 源库账号缺 {@code REPLICATION CLIENT}，页面却一直显示"运行中"，只能登服务器翻日志。
     *
     * <p>只取**最内层根因**（最后一条 {@code Caused by:}），整段栈在页面上没法读。
     * 作业正处于重启窗口时 REST 可能 404/超时，这类失败一律返回空，绝不影响状态机。
     */
    public java.util.Optional<String> jobRootCause(String jobId) {
        JsonNode body;
        try {
            body = send(request(uri("/jobs/" + encode(jobId) + "/exceptions")).GET().build(),
                    "查询作业异常");
        } catch (RuntimeException e) {
            return java.util.Optional.empty();
        }
        String root = body.path("root-exception").asText("");
        if (!root.isBlank()) {
            return java.util.Optional.of(summarize(root));
        }
        JsonNode exceptions = body.path("exceptions");
        if (exceptions.isArray() && !exceptions.isEmpty()) {
            String stack = exceptions.get(0).path("stacktrace").asText("");
            if (!stack.isBlank()) {
                return java.util.Optional.of(summarize(stack));
            }
        }
        return java.util.Optional.empty();
    }

    /** 从异常栈里取最内层原因；超长截断，避免把整段栈塞进运行记录。 */
    static String summarize(String stack) {
        if (stack == null || stack.isBlank()) {
            return "";
        }
        String[] lines = stack.split("\\R");
        String root = null;
        for (String line : lines) {
            String text = line.trim();
            if (text.startsWith("Caused by:")) {
                // 保留最后一个：越靠后越接近根因
                root = text;
            } else if (root == null && !text.isEmpty() && !text.startsWith("at ")) {
                root = text;
            }
        }
        if (root == null) {
            root = lines[0].trim();
        }
        return root.length() > 300 ? root.substring(0, 300) + "…" : root;
    }

    public CheckpointStatus jobCheckpoints(String jobId) {        JsonNode body = send(
                request(uri("/jobs/" + encode(jobId) + "/checkpoints")).GET().build(),
                "查询 checkpoint 状态");
        JsonNode counts = body.path("counts");
        JsonNode completed = body.path("latest").path("completed");

        Long lastId = null;
        Long lastSize = null;
        Long lastDuration = null;
        Instant lastAt = null;
        String externalPath = null;

        // latest.completed 在"还没成功过"时是空对象或缺失，此时保持 null（不是 0）
        if (!completed.isMissingNode() && !completed.isNull() && completed.isObject()) {
            lastId = nonNegative(completed.path("id").asLong(-1L));
            lastSize = nonNegative(completed.path("checkpointed_size").asLong(-1L));
            lastDuration = nonNegative(completed.path("end_to_end_duration").asLong(-1L));
            lastAt = instantOrNull(completed.path("trigger_timestamp"));
            String path = completed.path("external_path").asText("");
            externalPath = path.isBlank() ? null : path;
        }

        return new CheckpointStatus(
                countOrNull(counts, "completed"),
                countOrNull(counts, "failed"),
                countOrNull(counts, "restored"),
                countOrNull(counts, "in_progress"),
                countOrNull(counts, "total"),
                lastId,
                lastSize,
                lastDuration,
                lastAt,
                externalPath,
                Instant.now());
    }

    /** counts 里的计数：缺失或负数都算"没取到"。 */
    private static Long countOrNull(JsonNode counts, String field) {
        if (counts == null || counts.isMissingNode() || counts.isNull()) {
            return null;
        }
        JsonNode node = counts.path(field);
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        return nonNegative(node.asLong(-1L));
    }

    /** 单个顶点所有 subtask 的某个指标求和；取不到返回 null（不返回 0，避免"0 条也算采集成功"）。 */
    private Long vertexSum(String jobId, String vertexId, String metric) {
        if (vertexId == null || vertexId.isBlank()) {
            return null;
        }
        JsonNode body = send(
                request(uri("/jobs/" + encode(jobId) + "/vertices/" + encode(vertexId)
                        + "/subtasks/metrics?get=" + metric))
                        .GET().build(),
                "查询算子指标");
        return sumOf(body, metric);
    }

    /** Flink 返回 [{id,min,max,avg,sum,skew}, ...]，这里取各 subtask 的 sum 相加。 */
    private static Long sumOf(JsonNode array, String metric) {
        if (array == null || !array.isArray() || array.isEmpty()) {
            return null;
        }
        long total = 0;
        boolean seen = false;
        for (JsonNode item : array) {
            if (!metric.equals(item.path("id").asText(""))) {
                continue;
            }
            JsonNode sum = item.path("sum");
            if (!sum.isMissingNode() && !sum.isNull()) {
                total += sum.asLong();
                seen = true;
            }
        }
        return seen ? total : null;
    }

    /** 作业级 metrics 响应形如 [{id,value}]，取字符串再转数字。 */
    private static Long metricLong(JsonNode array, String id) {
        if (array == null || !array.isArray()) {
            return null;
        }
        for (JsonNode item : array) {
            if (id.equals(item.path("id").asText(""))) {
                String raw = item.path("value").asText("");
                if (raw.isBlank()) {
                    return null;
                }
                try {
                    return Long.parseLong(raw);
                } catch (NumberFormatException ex) {
                    return null;
                }
            }
        }
        return null;
    }

    /** 立即取消（不等待保存点）：{@code PATCH /jobs/{id}?mode=cancel}。 */
    public void cancel(String jobId) {
        send(request(uri("/jobs/" + encode(jobId) + "?mode=cancel"))
                .method("PATCH", HttpRequest.BodyPublishers.noBody())
                .build(), "取消作业");
    }

    /** 优雅停止：触发保存点后停止（drain=true，Flink 1.20 语义）。 */
    public void stop(String jobId) {
        stop(jobId, null, true);
    }

    /**
     * 触发「停止并保存点」（B14）。
     *
     * <p>与 {@link #stop(String, String, boolean)} 的区别：这里**自带 triggerId**。
     * Flink 1.20 的 `POST /jobs/:id/stop` 支持在 body 里指定 `triggerId`（[0-9a-f]{32}），
     * 于是平台可以确定性地用同一个 id 去查这次异步操作的结果，
     * 从而拿到 Flink 实际写出的保存点路径（{@code operation.location}）。
     *
     * <p>不自带 id 的话，只能先读响应里的 {@code request-id} 再轮询；
     * 那样一旦响应丢失（网络抖动/超时），这次保存点就彻底找不回来了。
     *
     * @return 实际使用的 triggerId
     */
    public String stopWithSavepoint(String jobId, String targetDirectory, String triggerId) {
        StringBuilder body = new StringBuilder("{\"drain\":true");
        if (triggerId != null && !triggerId.isBlank()) {
            body.append(",\"triggerId\":\"").append(escapeJson(triggerId)).append('"');
        }
        if (targetDirectory != null && !targetDirectory.isBlank()) {
            body.append(",\"targetDirectory\":\"").append(escapeJson(targetDirectory)).append('"');
        }
        body.append('}');
        JsonNode response = send(request(uri("/jobs/" + encode(jobId) + "/stop"))
                .method("POST", HttpRequest.BodyPublishers.ofString(body.toString()))
                .header("Content-Type", "application/json")
                .build(), "停止作业");
        String returned = response == null ? null : response.path("request-id").asText(null);
        return returned == null || returned.isBlank() ? triggerId : returned;
    }

    /**
     * 查询保存点异步操作的结果（{@code GET /jobs/:id/savepoints/:triggerId}）。
     *
     * <p>响应结构（Flink 1.20 官方 OpenAPI）：
     * {@code {"status":{"id":"IN_PROGRESS|COMPLETED"},"operation":{"location":"...","failure-cause":{...}}}}。
     */
    public SavepointOperation savepointOperation(String jobId, String triggerId) {
        JsonNode body = send(request(uri("/jobs/" + encode(jobId) + "/savepoints/" + encode(triggerId)))
                .GET().build(), "查询保存点状态");
        String status = body.path("status").path("id").asText("");
        JsonNode operation = body.path("operation");
        String location = operation.path("location").asText(null);
        JsonNode failure = operation.path("failure-cause");
        String failureCause = failure.isMissingNode() || failure.isNull() ? null : summarizeFailure(failure);
        return new SavepointOperation(status, location, failureCause);
    }

    /**
     * 把 Flink 的 {@code failure-cause} 压成**一句话人话**。
     *
     * <p>为什么必须压：Flink 返回的是
     * {@code {"class":..., "stack-trace":"...几十行...", "serialized-throwable":"rO0AB...base64..."}}，
     * 原样存进 run.message 会把列表页那一列撑爆（实测界面直接渲染出整段堆栈和 base64），
     * 用户也读不出根因。
     *
     * <p>取法：优先用最后一行 {@code Caused by:}（最贴近根因），其次首行异常，再退化为 class 名。
     */
    static String summarizeFailure(JsonNode failure) {
        String stack = failure.path("stack-trace").asText("");
        String first = failure.path("class").asText("");

        if (!stack.isBlank()) {
            String rootCause = null;
            String firstLine = null;
            for (String raw : stack.split("\\R")) {
                String line = raw.trim();
                if (line.isEmpty()) {
                    continue;
                }
                if (firstLine == null) {
                    firstLine = line;
                }
                if (line.startsWith("Caused by:")) {
                    rootCause = line.substring("Caused by:".length()).trim();
                }
            }
            String picked = rootCause != null ? rootCause : firstLine;
            if (picked != null) {
                return truncate(clean(picked), 300);
            }
        }
        if (!first.isBlank()) {
            return truncate(clean(first), 300);
        }
        return truncate(clean(failure.toString()), 300);
    }

    /** 去掉异常类前缀里的包名，读起来更像人话。 */
    private static String clean(String text) {
        return text.replaceAll("(?:[a-zA-Z_$][\\w$]*\\.){2,}([A-Z][\\w$]*)", "$1").trim();
    }

    private static String truncate(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max) + "…";
    }

    /**
     * 触发保存点删除（B03）：{@code POST /savepoint-disposal}，body 只有 {@code savepoint-path}。
     *
     * <p>为什么用 Flink 的接口而不是平台直接删目录：文件可能在 HDFS/S3 上，
     * 平台没有对应的 FS 客户端；由 Flink 处理才能覆盖所有它支持的存储。
     *
     * @return 删除操作的 triggerId
     */
    public String disposeSavepoint(String savepointPath, String triggerId) {
        StringBuilder body = new StringBuilder("{\"savepoint-path\":\"")
                .append(escapeJson(savepointPath)).append('"');
        if (triggerId != null && !triggerId.isBlank()) {
            body.append(",\"triggerId\":\"").append(escapeJson(triggerId)).append('"');
        }
        body.append('}');
        JsonNode response = send(request(uri("/savepoint-disposal"))
                .method("POST", HttpRequest.BodyPublishers.ofString(body.toString()))
                .header("Content-Type", "application/json")
                .build(), "删除保存点");
        String returned = response == null ? null : response.path("request-id").asText(null);
        return returned == null || returned.isBlank() ? triggerId : returned;
    }

    /** 查询保存点删除的结果：{@code GET /savepoint-disposal/:triggerId}。 */
    public SavepointOperation disposalOperation(String triggerId) {
        JsonNode body = send(request(uri("/savepoint-disposal/" + encode(triggerId)))
                .GET().build(), "查询保存点删除状态");
        String status = body.path("status").path("id").asText("");
        JsonNode operation = body.path("operation");
        JsonNode failure = operation.path("failure-cause");
        return new SavepointOperation(status, null,
                failure.isMissingNode() || failure.isNull() ? null : failure.toString());
    }

    /**
     * 一次保存点异步操作的结果。
     *
     * @param status       IN_PROGRESS / COMPLETED（Flink 原样返回）
     * @param location     保存点实际路径（分布式文件系统上就是 hdfs://、s3:// 全路径）
     * @param failureCause 失败原因原文（失败时才有）
     */
    public record SavepointOperation(String status, String location, String failureCause) {

        public boolean completed() {
            return "COMPLETED".equalsIgnoreCase(status);
        }

        public boolean failed() {
            return failureCause != null && !failureCause.isBlank();
        }
    }

    /** 优雅停止，可指定保存点目录与是否 drain。 */
    public void stop(String jobId, String targetDirectory, boolean drain) {
        StringBuilder body = new StringBuilder("{\"drain\":").append(drain);
        if (targetDirectory != null && !targetDirectory.isBlank()) {
            body.append(",\"targetDirectory\":\"").append(escapeJson(targetDirectory)).append('"');
        }
        body.append('}');
        send(request(uri("/jobs/" + encode(jobId) + "/stop"))
                .method("POST", HttpRequest.BodyPublishers.ofString(body.toString()))
                .header("Content-Type", "application/json")
                .build(), "停止作业");
    }

    /**
     * 集群资源规格（B16）：{@code GET /taskmanagers} 逐 TM 汇总硬件信息。
     *
     * <p>为什么不能只用 {@code /overview}：那里只有 slot 数。slot 够但内存不够时，
     * 作业会在运行期 OOM，而准入阶段"看起来是成功的"。
     *
     * <p>取不到（无 TM、接口异常）时返回 {@link ClusterResources#unknown()}，
     * 由调用方退化为"只看 slot 并如实说明内存未评估"——**不假装评估过**。
     */
    public ClusterResources clusterResources() {
        JsonNode body;
        try {
            body = send(request(uri("/taskmanagers")).GET().build(), "查询 TaskManager 资源");
        } catch (RuntimeException e) {
            return ClusterResources.unknown();
        }
        JsonNode list = body.path("taskmanagers");
        if (!list.isArray() || list.isEmpty()) {
            return ClusterResources.unknown();
        }
        int tms = 0;
        int cores = 0;
        long physical = 0;
        long free = 0;
        long managed = 0;
        for (JsonNode tm : list) {
            if (tm.path("blocked").asBoolean(false)) {
                // 被阻塞的 TM 不接新作业，不计入可用资源
                continue;
            }
            JsonNode hardware = tm.path("hardware");
            tms++;
            cores += hardware.path("cpuCores").asInt(0);
            physical += hardware.path("physicalMemory").asLong(0);
            free += hardware.path("freeMemory").asLong(0);
            managed += hardware.path("managedMemory").asLong(0);
        }
        if (tms == 0) {
            return ClusterResources.unknown();
        }
        return new ClusterResources(tms, cores, toMib(physical), toMib(free), toMib(managed));
    }

    /** 字节 → MiB（Flink 的 hardware.* 都是字节）。 */
    private static long toMib(long bytes) {
        return bytes <= 0 ? 0 : bytes / (1024L * 1024L);
    }

    /**
     * 集群概览（容量判断用）：{@code GET /overview}。
     *
     * <p>与 {@link #overview()}（作业列表，路径 {@code /jobs/overview}）不是同一个端点，
     * 名字相近容易混淆，因此这里单独命名为 {@code clusterOverview}。
     */
    public ClusterOverview clusterOverview() {
        JsonNode body = send(request(uri("/overview")).GET().build(), "查询集群概览");
        return new ClusterOverview(
                body.path("taskmanagers").asInt(0),
                body.path("slots-total").asInt(0),
                body.path("slots-available").asInt(0),
                body.path("jobs-running").asInt(0),
                body.path("flink-version").asText(""));
    }

    public List<JobStatus> overview() {
        JsonNode body = send(request(uri("/jobs/overview")).GET().build(), "查询作业概览");
        List<JobStatus> jobs = new ArrayList<>();
        for (JsonNode job : body.path("jobs")) {
            jobs.add(new JobStatus(
                    job.path("jid").asText(""),
                    job.path("name").asText(""),
                    job.path("state").asText("UNKNOWN"),
                    instantOrNull(job.path("start-time")),
                    instantOrNull(job.path("end-time"))));
        }
        return List.copyOf(jobs);
    }

    private HttpRequest.Builder request(URI uri) {
        return HttpRequest.newBuilder(uri).timeout(timeout).header("Accept", "application/json");
    }

    private URI uri(String path) {
        return URI.create(baseUri + path);
    }

    private JsonNode send(HttpRequest request, String action) {
        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new EngineException(
                        action + "失败：Flink 返回 HTTP " + response.statusCode(), response.statusCode(), null);
            }
            String body = response.body();
            if (body == null || body.isBlank()) {
                return objectMapper.createObjectNode();
            }
            return objectMapper.readTree(body);
        } catch (EngineException e) {
            throw e;
        } catch (IOException e) {
            throw new EngineException(action + "失败：无法连接 Flink REST（" + baseUri + "）", 0, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EngineException(action + "被中断", 0, e);
        }
    }

    private static Instant instantOrNull(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        long epochMillis = node.asLong(-1L);
        return epochMillis <= 0 ? null : Instant.ofEpochMilli(epochMillis);
    }

    private static String escapeJson(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
