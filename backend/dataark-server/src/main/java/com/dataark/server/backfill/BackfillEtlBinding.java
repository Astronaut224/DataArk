package com.dataark.server.backfill;

/**
 * 补数作业的 ETL 绑定（P3）。
 *
 * <p>为什么单独存一张表而不是给 {@code BackfillJobRecord} 加字段：
 * <ol>
 *   <li>作业记录已有 24 个组件，加字段会波及所有构造点（风险大于收益）；</li>
 *   <li>绑定信息是"创建时固化、执行期只读"的**不可变快照**，语义上本就该独立一张表；</li>
 *   <li>旧作业没有这一行 ⇒ 天然表示"非 ETL 补数"，向下兼容不需要迁移数据。</li>
 * </ol>
 *
 * @param jobId          补数作业 id
 * @param taskVersion    绑定的任务版本（**续跑必须用它**，不得读 current_version）
 * @param rulesVersion   ETL 规则版本（`sync_task.etl_rules_version`）
 * @param snapshotHash   版本快照的 SHA-256 前 16 位：续跑前比对，防止"版本被换掉"
 * @param projectionJson 计算列 [{sinkColumn, mysqlText}]（MysqlRenderer 产出，执行期原样使用）
 * @param filterSql      行过滤表达式（MySQL 方言）；null 表示无过滤
 */
public record BackfillEtlBinding(
        String jobId,
        int taskVersion,
        int rulesVersion,
        String snapshotHash,
        String projectionJson,
        String filterSql) {

    public boolean hasFilter() {
        return filterSql != null && !filterSql.isBlank();
    }
}
