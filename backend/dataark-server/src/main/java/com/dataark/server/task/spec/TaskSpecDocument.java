package com.dataark.server.task.spec;

import java.util.List;

/**
 * 任务版本的持久化快照（写入 {@code sync_task_version.spec_json}）。
 *
 * <p>**不含任何凭据**：只保存数据源 ID，提交时再解密密码组装引擎 TaskSpec。
 * 这样版本快照可以安全地展示与长期保存。
 *
 * @param sourceDatasourceId   源数据源 ID（必须为 MYSQL）
 * @param sinkDatasourceId     目标数据源 ID（必须为 DORIS）
 * @param sourceTables         同步的表（{@code db.table}，来自 route 的源表）
 * @param routes               表映射与字段映射
 * @param parallelism          并行度
 * @param schemaChangeBehavior schema.change.behavior
 * @param serverId             MySQL CDC server-id（形如 {@code 5400-5404}），同一集群内必须唯一
 * @param sequenceColumn       可选的 Doris sequence 列（目标列名）；设置后迟到的旧值不会覆盖新值（B05）
 * @param sharedTableWriteAcknowledged 是否已**显式确认**"接受与其它任务写重叠的列"。
 *                             <p>默认 false：存在重叠时保存被拒（ADR-0047）。勾选后保存成功，
 *                             确认动作与重叠清单一起写进审计，便于事后追溯。
 *                             老版本快照没有该字段，反序列化为 false（即未确认）。
 * @param partialColumnUpdate  是否允许"只写部分列"（Doris Stream Load {@code partial_columns}）。
 *                             <p>只有同步列子集时才需要，且**仅 UNIQUE KEY merge-on-write 表支持**；
 *                             不开这个开关时，只写部分列会让 Doris 把未同步列覆盖成默认值/NULL。
 *                             老版本快照里没有这个字段，反序列化为 false。
 */
public record TaskSpecDocument(
        String sourceDatasourceId,
        String sinkDatasourceId,
        List<String> sourceTables,
        List<TableRouteSpec> routes,
        int parallelism,
        String schemaChangeBehavior,
        String serverId,
        String sequenceColumn,
        boolean partialColumnUpdate,
        boolean sharedTableWriteAcknowledged,
        boolean etlEnabled,
        int etlRulesVersion,
        com.dataark.server.engine.cluster.ExecutionMode executionMode) {

    /** 当前 ETL 规则格式版本（与 {@link EtlTableConfig#CURRENT_EXPRESSION_AST_VERSION} 独立演进）。 */
    public static final int CURRENT_ETL_RULES_VERSION = 1;

    public TaskSpecDocument {
        sourceTables = sourceTables == null ? List.of() : List.copyOf(sourceTables);
        routes = routes == null ? List.of() : List.copyOf(routes);
        if (etlRulesVersion <= 0) {
            etlRulesVersion = CURRENT_ETL_RULES_VERSION;
        }
        // 旧快照没有该字段 → null，按 SHARED 处理（历史行为不变；专属模式必须显式选择）
        if (executionMode == null) {
            executionMode = com.dataark.server.engine.cluster.ExecutionMode.SHARED;
        }
    }

    /**
     * 兼容旧调用（带 ETL 字段但不带执行模式）：默认 SHARED。
     *
     * <p>为什么单独补这一个：加 {@code executionMode} 之前，已有调用点（含测试）用的是
     * 12 参构造；保留它可以让"加字段"不变成一次大范围改动。
     */
    public TaskSpecDocument(
            String sourceDatasourceId,
            String sinkDatasourceId,
            List<String> sourceTables,
            List<TableRouteSpec> routes,
            int parallelism,
            String schemaChangeBehavior,
            String serverId,
            String sequenceColumn,
            boolean partialColumnUpdate,
            boolean sharedTableWriteAcknowledged,
            boolean etlEnabled,
            int etlRulesVersion) {
        this(sourceDatasourceId, sinkDatasourceId, sourceTables, routes, parallelism,
                schemaChangeBehavior, serverId, sequenceColumn, partialColumnUpdate,
                sharedTableWriteAcknowledged, etlEnabled, etlRulesVersion,
                com.dataark.server.engine.cluster.ExecutionMode.SHARED);
    }

    /**
     * 兼容旧调用（不带 ETL 字段）：**ETL 默认关闭、规则版本取当前值**。
     *
     * <p>这是"旧任务不需要重新配置"的关键：既有保存路径一行不改，落盘时 {@code etlEnabled=false}。
     */
    public TaskSpecDocument(
            String sourceDatasourceId,
            String sinkDatasourceId,
            List<String> sourceTables,
            List<TableRouteSpec> routes,
            int parallelism,
            String schemaChangeBehavior,
            String serverId,
            String sequenceColumn,
            boolean partialColumnUpdate,
            boolean sharedTableWriteAcknowledged) {
        this(sourceDatasourceId, sinkDatasourceId, sourceTables, routes, parallelism,
                schemaChangeBehavior, serverId, sequenceColumn, partialColumnUpdate,
                sharedTableWriteAcknowledged, false, CURRENT_ETL_RULES_VERSION,
                com.dataark.server.engine.cluster.ExecutionMode.SHARED);
    }

    /** 兼容旧调用（不带共享写入确认）。 */
    public TaskSpecDocument(
            String sourceDatasourceId,
            String sinkDatasourceId,
            List<String> sourceTables,
            List<TableRouteSpec> routes,
            int parallelism,
            String schemaChangeBehavior,
            String serverId,
            String sequenceColumn,
            boolean partialColumnUpdate) {
        this(sourceDatasourceId, sinkDatasourceId, sourceTables, routes, parallelism,
                schemaChangeBehavior, serverId, sequenceColumn, partialColumnUpdate, false);
    }

    /** 兼容旧调用（不带部分列更新开关）。 */
    public TaskSpecDocument(
            String sourceDatasourceId,
            String sinkDatasourceId,
            List<String> sourceTables,
            List<TableRouteSpec> routes,
            int parallelism,
            String schemaChangeBehavior,
            String serverId,
            String sequenceColumn) {
        this(sourceDatasourceId, sinkDatasourceId, sourceTables, routes, parallelism,
                schemaChangeBehavior, serverId, sequenceColumn, false);
    }
}
