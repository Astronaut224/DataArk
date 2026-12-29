package com.dataark.engine.flinksql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class FlinkSqlL4ValidatorTest {

    private static final String PROBE_DDL = """
            CREATE TABLE `dataark_l4_probe` (
              `id` INT NOT NULL,
              PRIMARY KEY (`id`) NOT ENFORCED
            ) WITH (
              'connector' = 'mysql-cdc',
              'hostname' = '127.0.0.1',
              'port' = '3306',
              'username' = 'u',
              'password' = 'p',
              'database-name' = 'db',
              'table-name' = 'probe',
              'server-id' = '5401-5402'
            )
            """;

    @Test
    @DisplayName("依赖目录不存在时返回 unavailable，不折叠成通过")
    void unavailableWhenDirectoriesMissing() {
        FlinkSqlL4Validator validator = new FlinkSqlL4Validator(
                Path.of("missing-flink-home"), Path.of("missing-cdc-home"));
        FlinkSqlCompileResult result = validator.compile(List.of("CREATE TABLE x (id INT)"));
        assertThat(result.available()).isFalse();
        assertThat(result.compiled()).isFalse();
        assertThat(result.detail()).contains("lib");
    }

    @Test
    @DisplayName("环境变量已配置时：真实 Flink Planner 离线编译 PASSED，非法 DDL FAILED")
    void realPlannerCompiles() {
        FlinkSqlOfflineCompiler compiler = FlinkSqlL4Validator.fromEnvironment();
        FlinkSqlCompileResult probe = compiler.compile(List.of(PROBE_DDL));
        assumeTrue(probe.available(), "当前环境未配置 Flink SQL L4 依赖");
        assertThat(probe.compiled()).isTrue();

        FlinkSqlCompileResult failed = compiler.compile(List.of("SELECT FROM"));
        assertThat(failed.available()).isTrue();
        assertThat(failed.compiled()).isFalse();
        assertThat(failed.detail()).isNotBlank();
    }

    @Test
    @DisplayName("环境已配置时：完整生成 SQL（含两表 CDC 与 Doris DDL）可离线编译")
    void generatedSqlCompilesWhenFlinkHomeConfigured() {
        FlinkSqlOfflineCompiler compiler = FlinkSqlL4Validator.fromEnvironment();
        FlinkSqlDraftCompiler draftCompiler = new FlinkSqlDraftCompiler(compiler);
        FlinkSqlCompileResult probe = compiler.compile(List.of(PROBE_DDL));
        assumeTrue(probe.available(), "当前环境未配置 Flink SQL L4 依赖");

        FlinkSqlValidationResult result = draftCompiler.validate(FlinkSqlDraftCompilerTestSupport.input());
        assertThat(result.status())
                .as("problems=%s, l4=%s", result.problems(), result.l4())
                .isEqualTo(FlinkSqlStatus.PASSED);
        assertThat(result.l4().available()).isTrue();
        assertThat(result.l4().compiled()).isTrue();
        assertThat(result.previewSql()).contains("'connector' = 'mysql-cdc'")
                .contains("'connector' = 'doris'");
    }
}
