package com.dataark.server.task.flinksql;

import com.dataark.engine.flink.FlinkRestClient;
import com.dataark.engine.flink.JobStatus;
import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.api.ErrorCodes;
import com.dataark.server.config.EngineProperties;
import com.dataark.server.engine.cluster.ClusterEndpoint;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * 锁定 Flink 1.20.1 SQL Client（embedded -f）的真实运行器。
 *
 * <p>提交：把完整 SQL 写入仅属主可读写的临时文件，设置 {@code FLINK_CONF_DIR} 指向
 * 本次专属集群 REST 端点、{@code FLINK_LIB_DIR} 指向该集群独立 lib（不修改共享集群），
 * 执行 {@code sql-client.sh embedded -f}，解析 Job ID（输出缺失时从该 REST 按作业名回查），
 * 在 {@code finally} 删除临时目录。状态/取消/根因使用同一专属集群 REST。
 */
@Service
public class SqlClientFlinkSqlJobRunner implements FlinkSqlJobRunner {

    private static final Logger log = LoggerFactory.getLogger(SqlClientFlinkSqlJobRunner.class);
    private static final Pattern JOB_ID = Pattern.compile("Job ID:\\s*([0-9a-f]{32})");
    private static final int OUTPUT_TAIL = 3000;

    private final EngineProperties properties;
    private final CommandExecutor commandExecutor;

    @Autowired
    public SqlClientFlinkSqlJobRunner(EngineProperties properties) {
        this(properties, SqlClientFlinkSqlJobRunner::executeProcess);
    }

    /** 测试注入命令执行器；真实生产使用 {@link #executeProcess}。 */
    SqlClientFlinkSqlJobRunner(EngineProperties properties, CommandExecutor commandExecutor) {
        this.properties = properties;
        this.commandExecutor = commandExecutor;
    }

    @Override
    public void requireReady() {
        List<String> problems = new ArrayList<>();
        Path flinkHome = path(properties.flinkHome());
        if (flinkHome == null) {
            problems.add("未配置 dataark.engine.flink-home");
        } else {
            if (!Files.isRegularFile(flinkHome.resolve("bin").resolve("sql-client.sh"))) {
                problems.add("Flink home 缺少 bin/sql-client.sh：" + flinkHome);
            }
            if (!Files.isDirectory(flinkHome.resolve("lib"))) {
                problems.add("Flink home 缺少 lib 目录：" + flinkHome);
            }
        }
        Path cdcHome = path(properties.flinkCdcHome());
        if (cdcHome == null) {
            problems.add("未配置 dataark.engine.flink-cdc-home");
        } else {
            Path cdcLib = cdcHome.resolve("lib");
            if (!Files.isDirectory(cdcLib)) {
                problems.add("Flink CDC home 缺少 lib 目录：" + cdcHome);
            } else {
                boolean mysql = false;
                boolean doris = false;
                boolean driver = false;
                try (Stream<Path> jars = Files.list(cdcLib)) {
                    for (Path jar : jars.toList()) {
                        String name = jar.getFileName().toString().toLowerCase(Locale.ROOT);
                        mysql |= name.startsWith("flink-cdc-pipeline-connector-mysql");
                        doris |= name.startsWith("flink-cdc-pipeline-connector-doris");
                        driver |= name.startsWith("mysql-connector-j");
                    }
                } catch (IOException e) {
                    problems.add("无法读取 Flink CDC lib：" + cdcHome);
                }
                if (!mysql || !doris) {
                    problems.add("Flink CDC lib 缺少 mysql/doris pipeline connector jar：" + cdcLib);
                }
                if (!driver) {
                    problems.add("Flink CDC lib 缺少 mysql-connector-j jar：" + cdcLib);
                }
            }
        }
        if (!problems.isEmpty()) {
            throw new ApiException(HttpStatus.CONFLICT, ErrorCodes.FLINK_SQL_ENGINE_NOT_CONFIGURED,
                    "Flink SQL 运行器配置不完整：" + String.join("；", problems));
        }
    }

    @Override
    public SubmittedJob submit(String sqlText, String jobName, ClusterEndpoint endpoint,
                               Path flinkLibDir) {
        requireReady();
        if (sqlText == null || sqlText.isBlank()) {
            throw new IllegalStateException("提交的 SQL 为空");
        }
        if (endpoint == null || endpoint.restUrl() == null || endpoint.restUrl().isBlank()) {
            throw new IllegalStateException("缺少专属集群端点");
        }
        if (flinkLibDir == null || !Files.isDirectory(flinkLibDir)) {
            throw new IllegalStateException("专属集群 lib 不存在：" + flinkLibDir);
        }
        Path workDir = null;
        try {
            workDir = Files.createTempDirectory("dataark-flinksql-");
            restrictDirectory(workDir);
            Path sqlFile = workDir.resolve("job.sql");
            Files.writeString(sqlFile, sqlText, StandardCharsets.UTF_8);
            restrictFile(sqlFile);
            Path confDir = Files.createDirectories(workDir.resolve("conf"));
            Path logDir = Files.createDirectories(workDir.resolve("log"));
            Path pidDir = Files.createDirectories(workDir.resolve("pid"));
            Files.writeString(confDir.resolve("flink-conf.yaml"),
                    clientConf(jobName, endpoint), StandardCharsets.UTF_8);

            Map<String, String> env = new HashMap<>();
            env.put("FLINK_HOME", properties.flinkHome());
            env.put("FLINK_CONF_DIR", confDir.toString());
            env.put("FLINK_LIB_DIR", flinkLibDir.toString());
            env.put("FLINK_LOG_DIR", logDir.toString());
            env.put("FLINK_PID_DIR", pidDir.toString());

            List<String> command = List.of(
                    Path.of(properties.flinkHome()).resolve("bin").resolve("sql-client.sh").toString(),
                    "embedded", "-f", sqlFile.toString());
            CommandResult result = commandExecutor.run(command, env, workDir,
                    properties.submitTimeout());
            String safeOutput = FlinkSqlSecretRedactor.tail(
                    FlinkSqlSecretRedactor.redact(result.output()), OUTPUT_TAIL);
            if (result.exitCode() != 0) {
                throw new IllegalStateException("Flink SQL Client 提交失败（退出码 "
                        + result.exitCode() + "）：" + safeOutput);
            }
            String jobId = parseJobId(result.output());
            if (jobId == null) {
                jobId = findJobIdByName(jobName, endpoint);
            }
            if (jobId == null) {
                throw new IllegalStateException("Flink SQL Client 输出中未找到 Job ID，且专属集群 REST 未找到作业 "
                        + jobName + "：" + safeOutput);
            }
            return new SubmittedJob(jobId, safeOutput);
        } catch (IOException e) {
            throw new IllegalStateException("准备 Flink SQL Client 临时文件失败：" + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Flink SQL Client 提交被中断");
        } finally {
            deleteRecursively(workDir);
        }
    }

    @Override
    public JobStatus status(String jobId, ClusterEndpoint endpoint) {
        return rest(endpoint).status(jobId);
    }

    @Override
    public void cancel(String jobId, ClusterEndpoint endpoint) {
        rest(endpoint).cancel(jobId);
    }

    @Override
    public Optional<String> rootCause(String jobId, ClusterEndpoint endpoint) {
        return rest(endpoint).jobRootCause(jobId)
                .map(text -> FlinkSqlSecretRedactor.tail(FlinkSqlSecretRedactor.redact(text), 400));
    }

    static String parseJobId(String output) {
        Matcher matcher = JOB_ID.matcher(output == null ? "" : output);
        return matcher.find() ? matcher.group(1) : null;
    }

    String clientConf(String jobName, ClusterEndpoint endpoint) {
        String restHost = host(endpoint.restUrl());
        String rpcHost = host(endpoint.rpcAddress());
        int rpcPort = port(endpoint.rpcAddress());
        return """
                # 由 DataArk 为一次 Flink SQL 运行生成；不含凭据
                execution.target: remote
                rest.address: %s
                rest.port: %d
                jobmanager.rpc.address: %s
                jobmanager.rpc.port: %d
                parallelism.default: 1
                pipeline.name: %s
                """.formatted(restHost, endpoint.restPort(), rpcHost, rpcPort, jobName);
    }

    private String findJobIdByName(String jobName, ClusterEndpoint endpoint) {
        try {
            return rest(endpoint).overview().stream()
                    .filter(job -> jobName.equals(job.name()))
                    .map(JobStatus::jobId)
                    .findFirst()
                    .orElse(null);
        } catch (RuntimeException e) {
            log.warn("提交输出无 Job ID，按作业名回查专属集群失败：{}", e.getClass().getSimpleName());
            return null;
        }
    }

    private FlinkRestClient rest(ClusterEndpoint endpoint) {
        if (endpoint == null || endpoint.restUrl() == null || endpoint.restUrl().isBlank()) {
            throw new IllegalStateException("缺少专属集群 REST 端点");
        }
        return new FlinkRestClient(endpoint.restUrl());
    }

    private static String host(String address) {
        if (address == null) {
            return "127.0.0.1";
        }
        String value = address.trim();
        int slash = value.indexOf("://");
        if (slash >= 0) {
            value = value.substring(slash + 3);
        }
        int colon = value.lastIndexOf(':');
        return colon > 0 ? value.substring(0, colon) : value;
    }

    private static int port(String address) {
        if (address == null) {
            return 0;
        }
        String value = address.trim();
        int colon = value.lastIndexOf(':');
        try {
            return colon >= 0 ? Integer.parseInt(value.substring(colon + 1)) : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static Path path(String value) {
        return value == null || value.isBlank() ? null : Path.of(value.trim());
    }

    private static void restrictFile(Path file) {
        try {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException e) {
            log.debug("当前文件系统不支持 POSIX 0600 权限设置：{}", file.getFileName());
        }
    }

    private static void restrictDirectory(Path directory) {
        try {
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        } catch (UnsupportedOperationException | IOException e) {
            log.debug("当前文件系统不支持 POSIX 0700 权限设置");
        }
    }

    private static void deleteRecursively(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    log.debug("删除临时文件失败：{}", path.getFileName());
                }
            });
        } catch (IOException e) {
            log.debug("遍历 Flink SQL Client 临时目录失败");
        }
    }

    private static CommandResult executeProcess(List<String> command, Map<String, String> env,
                                                Path workingDir, int timeoutSeconds)
            throws IOException, InterruptedException {
        Path stdout = Files.createTempFile(workingDir, "sql-client-", ".log");
        try {
            ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
            builder.directory(workingDir.toFile());
            builder.environment().putAll(env);
            builder.redirectOutput(stdout.toFile());
            Process process = builder.start();
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IllegalStateException("Flink SQL Client 提交超时（" + timeoutSeconds
                        + "s），已强制结束 CLI 进程");
            }
            return new CommandResult(process.exitValue(), Files.readString(stdout, StandardCharsets.UTF_8));
        } finally {
            Files.deleteIfExists(stdout);
        }
    }

    /** 测试替身：真实实现把 SQL Client 进程输出写临时文件后返回。 */
    @FunctionalInterface
    interface CommandExecutor {
        CommandResult run(List<String> command, Map<String, String> env, Path workingDir,
                          int timeoutSeconds) throws IOException, InterruptedException;
    }

    record CommandResult(int exitCode, String output) {
        public CommandResult {
            output = output == null ? "" : output;
        }
    }
}
