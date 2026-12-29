package com.dataark.server.task.flinksql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dataark.server.common.api.ApiException;
import com.dataark.server.config.EngineProperties;
import com.dataark.server.engine.cluster.ClusterEndpoint;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** SQL Client 运行器：0600 临时 SQL、独立 lib/conf 环境、清理与脱敏（不启动真实 Flink）。 */
class SqlClientFlinkSqlJobRunnerTest {

    @TempDir
    private Path temp;

    private Path flinkHome;
    private Path cdcHome;
    private Path libDir;

    private static EngineProperties engine(String flinkHome, String cdcHome) {
        return new EngineProperties(cdcHome, flinkHome, "http://127.0.0.1:8081",
                List.of(), List.of(), 60, "file:///tmp/savepoints", 15, 512, 3600,
                30, true, true, 20, 0, 64, "30s", "file:///tmp/checkpoints", null, 3);
    }

    @BeforeEach
    void setUp() throws Exception {
        flinkHome = temp.resolve("flink");
        Files.createDirectories(flinkHome.resolve("bin"));
        Files.writeString(flinkHome.resolve("bin").resolve("sql-client.sh"), "#!/bin/sh\n");
        Files.createDirectories(flinkHome.resolve("lib"));
        Files.writeString(flinkHome.resolve("lib").resolve("flink-dist-1.20.1.jar"), "x");
        cdcHome = temp.resolve("flink-cdc");
        Files.createDirectories(cdcHome.resolve("lib"));
        Files.writeString(cdcHome.resolve("lib").resolve("flink-cdc-pipeline-connector-mysql-3.7.0.jar"), "x");
        Files.writeString(cdcHome.resolve("lib").resolve("flink-cdc-pipeline-connector-doris-3.7.0.jar"), "x");
        Files.writeString(cdcHome.resolve("lib").resolve("mysql-connector-j-8.0.33.jar"), "x");
        libDir = temp.resolve("cluster-lib");
        Files.createDirectories(libDir);
        Files.writeString(libDir.resolve("flink-dist-1.20.1.jar"), "x");
    }

    @Test
    @DisplayName("提交：0600 SQL 文件、远程 conf、环境变量与提交后清理")
    void submitWritesSecureTempSqlAndDeletesIt() throws Exception {
        AtomicReference<List<String>> command = new AtomicReference<>();
        AtomicReference<Map<String, String>> environment = new AtomicReference<>();
        AtomicReference<Path> workDir = new AtomicReference<>();
        AtomicReference<String> sql = new AtomicReference<>();
        AtomicReference<String> conf = new AtomicReference<>();
        AtomicReference<Set<PosixFilePermission>> permissions = new AtomicReference<>();
        SqlClientFlinkSqlJobRunner runner = new SqlClientFlinkSqlJobRunner(
                engine(flinkHome.toString(), cdcHome.toString()),
                (cmd, env, work, timeout) -> {
                    command.set(cmd);
                    environment.set(Map.copyOf(env));
                    workDir.set(work);
                    Path sqlFile = work.resolve("job.sql");
                    sql.set(Files.readString(sqlFile));
                    conf.set(Files.readString(work.resolve("conf/flink-conf.yaml")));
                    if (Files.getFileStore(sqlFile).supportsFileAttributeView("posix")) {
                        permissions.set(Files.getPosixFilePermissions(sqlFile));
                    }
                    return new SqlClientFlinkSqlJobRunner.CommandResult(0,
                            "Submitting job\nJob ID: 0123456789abcdef0123456789abcdef\n");
                });

        FlinkSqlJobRunner.SubmittedJob submitted = runner.submit(
                "CREATE TABLE t;\nINSERT INTO t;", "dataark-flink-sql-task-v1-run",
                new ClusterEndpoint("http://127.0.0.1:18999", "127.0.0.1:19000", 18999), libDir);

        assertThat(submitted.jobId()).isEqualTo("0123456789abcdef0123456789abcdef");
        assertThat(submitted.outputTail()).contains("Job ID:");
        assertThat(sql.get()).isEqualTo("CREATE TABLE t;\nINSERT INTO t;");
        assertThat(command.get()).containsExactly(
                flinkHome.resolve("bin/sql-client.sh").toString(), "embedded", "-f",
                workDir.get().resolve("job.sql").toString());
        assertThat(environment.get())
                .containsEntry("FLINK_HOME", flinkHome.toString())
                .containsEntry("FLINK_LIB_DIR", libDir.toString())
                .containsEntry("FLINK_CONF_DIR", workDir.get().resolve("conf").toString());
        assertThat(conf.get())
                .contains("execution.target: remote")
                .contains("rest.address: 127.0.0.1")
                .contains("rest.port: 18999")
                .contains("jobmanager.rpc.port: 19000")
                .contains("parallelism.default: 1")
                .contains("pipeline.name: dataark-flink-sql-task-v1-run");
        if (permissions.get() != null) {
            assertThat(permissions.get()).containsOnly(
                    PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
        }
        assertThat(Files.exists(workDir.get())).isFalse();
    }

    @Test
    @DisplayName("提交失败：输出脱敏，临时目录仍被删除")
    void failureSanitizesOutputAndDeletesTempDir() {
        AtomicReference<Path> workDir = new AtomicReference<>();
        SqlClientFlinkSqlJobRunner runner = new SqlClientFlinkSqlJobRunner(
                engine(flinkHome.toString(), cdcHome.toString()),
                (cmd, env, work, timeout) -> {
                    workDir.set(work);
                    return new SqlClientFlinkSqlJobRunner.CommandResult(1,
                            "ERROR password=super-secret\nCREATE TABLE x ('password' = 'another-secret');\n"
                                    + "{\"password\":\"json-secret\"}");
                });

        assertThatThrownBy(() -> runner.submit("SELECT 1;", "job",
                new ClusterEndpoint("http://127.0.0.1:18999", "127.0.0.1:19000", 18999), libDir))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("退出码 1")
                .hasMessageContaining("password=******")
                .hasMessageContaining("'password' = '******'")
                .hasMessageContaining("\"password\":\"******\"")
                .hasMessageNotContaining("super-secret")
                .hasMessageNotContaining("another-secret")
                .hasMessageNotContaining("json-secret");
        assertThat(Files.exists(workDir.get())).isFalse();
    }

    @Test
    @DisplayName("输出没有 Job ID 时可解析；配置缺失时 requireReady 明确拒绝")
    void parseAndConfigurationChecks() {
        assertThat(SqlClientFlinkSqlJobRunner.parseJobId(
                "Job ID: 0123456789abcdef0123456789abcdef")).isEqualTo(
                "0123456789abcdef0123456789abcdef");
        assertThat(SqlClientFlinkSqlJobRunner.parseJobId("no id")).isNull();

        SqlClientFlinkSqlJobRunner missing = new SqlClientFlinkSqlJobRunner(
                engine("", ""));
        assertThatThrownBy(missing::requireReady)
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("运行器配置不完整");
    }
}
