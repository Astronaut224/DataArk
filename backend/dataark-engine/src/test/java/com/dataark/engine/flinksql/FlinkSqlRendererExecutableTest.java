package com.dataark.engine.flinksql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 运行期执行 SQL 与脱敏预览的边界：真实口令只出现在执行语句中，预览仍固定掩码。 */
class FlinkSqlRendererExecutableTest {

    private static FlinkSqlDraftInput input() {
        return FlinkSqlDraftCompilerTestSupport.input();
    }

    private static FlinkSqlQuery query() {
        FlinkSqlValidationResult result = new FlinkSqlDraftCompiler(
                statements -> FlinkSqlCompileResult.passed()).validate(input());
        assertThat(result.status()).isEqualTo(FlinkSqlStatus.PASSED);
        return result.query();
    }

    @Test
    @DisplayName("执行版渲染使用真实口令，sink 开启 delete，预览仍全部掩码")
    void executableStatementsUseRealPasswords() {
        String sourcePassword = "src-pa'ss";
        String sinkPassword = "sink-pa'ss";
        List<String> statements = FlinkSqlRenderer.renderExecutableStatements(
                query(), input(), sourcePassword, sinkPassword);

        assertThat(statements).hasSize(4);
        assertThat(statements.get(0)).contains("'password' = 'src-pa''ss'")
                .contains("'server-id' = '5401-5402'");
        assertThat(statements.get(1)).contains("'password' = 'src-pa''ss'");
        assertThat(statements.get(2)).contains("'password' = 'sink-pa''ss'")
                .contains("'sink.enable-delete' = 'true'");
        assertThat(statements.get(3)).startsWith("INSERT INTO");

        FlinkSqlRendered preview = FlinkSqlRenderer.render(query(), input(),
                FlinkSqlRenderer.SinkBinding.ACTUAL);
        assertThat(preview.previewSql()).contains("'password' = '******'")
                .contains("'sink.enable-delete' = 'true'")
                .doesNotContain(sourcePassword).doesNotContain(sinkPassword);
        assertThat(preview.previewSql()).doesNotContain("sink-pa");
    }

    @Test
    @DisplayName("执行版渲染必须有凭据；缺少任一侧立即拒绝")
    void executableStatementsRequireBothPasswords() {
        assertThatThrownBy(() -> FlinkSqlRenderer.renderExecutableStatements(
                query(), input(), null, "sink"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("凭据");
        assertThatThrownBy(() -> FlinkSqlRenderer.renderExecutableStatements(
                query(), input(), "src", null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
