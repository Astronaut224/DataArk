package com.dataark.engine.flinksql;

import java.util.List;

/**
 * Flink SQL 执行计划的唯一构造入口。
 *
 * <p>预览、L4 和提交消费同一份语义计划：DDL/INSERT 与连接器语义（包括
 * {@code sink.enable-delete=true}）完全相同，只在适配器边缘替换凭据、运行期标识和
 * 目标表绑定。L4 需要离线编译，因此把 Doris {@code table.identifier} 替换为空占位值；
 * 否则 Doris connector 在 delete 语义下会访问 FE，离线编译无法进行。
 */
public final class FlinkSqlExecutionPlan {

    private final FlinkSqlQuery query;
    private final FlinkSqlDraftInput input;
    private final FlinkSqlRuntimeSettings settings;

    private FlinkSqlExecutionPlan(FlinkSqlQuery query, FlinkSqlDraftInput input,
                                  FlinkSqlRuntimeSettings settings) {
        this.query = query;
        this.input = input;
        this.settings = settings;
    }

    public static FlinkSqlExecutionPlan of(FlinkSqlQuery query, FlinkSqlDraftInput input,
                                           FlinkSqlRuntimeSettings settings) {
        if (query == null || input == null || settings == null) {
            throw new IllegalArgumentException("执行计划缺少查询模型、输入或运行时设置");
        }
        return new FlinkSqlExecutionPlan(query, input, settings);
    }

    public FlinkSqlRuntimeSettings settings() {
        return settings;
    }

    public int checkpointsRetained() {
        return settings.checkpointsRetained();
    }

    /** 预览：完整计划（运行时 SET + DDL + INSERT），凭据固定掩码、目标表为真实绑定。 */
    public String previewSql() {
        return script(FlinkSqlRenderer.render(query, input, FlinkSqlRenderer.SinkBinding.ACTUAL)
                .statements());
    }

    /** 提交：同一语义计划，只替换真实凭据与真实运行期标识。 */
    public String submitSql(String sourcePassword, String sinkPassword) {
        return script(FlinkSqlRenderer.renderExecutableStatements(
                query, input, sourcePassword, sinkPassword));
    }

    /** L4 编译输入：DDL + INSERT，delete 语义不变；目标表绑定使用离线占位值。 */
    public List<String> compileStatements() {
        return FlinkSqlRenderer.render(query, input, FlinkSqlRenderer.SinkBinding.L4_PLACEHOLDER)
                .statements();
    }

    private String script(List<String> ddlAndInsert) {
        StringBuilder sql = new StringBuilder();
        sql.append(settings.clusterConfigComment()).append('\n');
        for (String statement : settings.setStatements()) {
            sql.append(statement).append(";\n");
        }
        sql.append('\n');
        sql.append(String.join(";\n\n", ddlAndInsert)).append(";\n");
        return sql.toString();
    }
}
