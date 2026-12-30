package com.dataark.engine.flinksql;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 预览、L4 与提交共享语义计划；差异只允许出现在凭据、运行期标识和目标表绑定。 */
class FlinkSqlExecutionPlanTest {

    private static FlinkSqlDraftInput input() {
        return FlinkSqlDraftCompilerTestSupport.input();
    }

    private static FlinkSqlQuery query() {
        FlinkSqlValidationResult result = new FlinkSqlDraftCompiler(
                statements -> FlinkSqlCompileResult.passed()).validate(input());
        assertThat(result.status()).isEqualTo(FlinkSqlStatus.PASSED);
        return result.query();
    }

    private static FlinkSqlExecutionPlan plan() {
        return FlinkSqlExecutionPlan.of(query(), input(),
                new FlinkSqlRuntimeSettings("job-name", "30s", "EXACTLY_ONCE", 3, 1));
    }

    @Test
    @DisplayName("预览包含运行时 SET、集群保留数说明、掩码凭据和真实目标表")
    void previewIncludesRuntimeSettingsAndMaskedCredentials() {
        String preview = plan().previewSql();

        assertThat(preview)
                .contains("-- 专属集群配置：execution.checkpointing.num-retained = 3")
                .contains("SET 'pipeline.name' = 'job-name'")
                .contains("SET 'parallelism.default' = '1'")
                .contains("SET 'execution.checkpointing.interval' = '30s'")
                .contains("SET 'execution.checkpointing.mode' = 'EXACTLY_ONCE'")
                .contains("'sink.enable-delete' = 'true'")
                .contains("'table.identifier' = 'demo.order_wide'")
                .contains("'password' = '******'")
                .doesNotContain("SET 'execution.checkpointing.num-retained'");
    }

    @Test
    @DisplayName("L4 保持 delete=true 与同一 INSERT，只把目标表绑定替换为占位值")
    void l4KeepsSemanticsButUsesPlaceholderTarget() {
        List<String> l4 = plan().compileStatements();
        List<String> actual = FlinkSqlRenderer.render(query(), input(),
                FlinkSqlRenderer.SinkBinding.ACTUAL).statements();

        assertThat(l4).hasSize(4);
        assertThat(l4.get(0)).isEqualTo(actual.get(0));
        assertThat(l4.get(1)).isEqualTo(actual.get(1));
        assertThat(l4.get(3)).isEqualTo(actual.get(3));
        assertThat(l4.get(2))
                .contains("'sink.enable-delete' = 'true'")
                .contains("'table.identifier' = ''")
                .doesNotContain("'table.identifier' = 'demo.order_wide'");
        assertThat(actual.get(2))
                .contains("'sink.enable-delete' = 'true'")
                .contains("'table.identifier' = 'demo.order_wide'");
    }

    @Test
    @DisplayName("提交只替换真实凭据与真实运行期标识，语义选项保持一致")
    void submitReplacesOnlyCredentialsAndRuntimeIdentifiers() {
        String submit = plan().submitSql("src-pa'ss", "sink-pa'ss");

        assertThat(submit)
                .contains("'password' = 'src-pa''ss'")
                .contains("'password' = 'sink-pa''ss'")
                .contains("SET 'pipeline.name' = 'job-name'")
                .contains("-- 专属集群配置：execution.checkpointing.num-retained = 3")
                .contains("'sink.enable-delete' = 'true'")
                .contains("'table.identifier' = 'demo.order_wide'")
                .doesNotContain("'password' = '******'")
                .doesNotContain("SET 'execution.checkpointing.num-retained'");
    }
}
