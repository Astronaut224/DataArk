package com.dataark.server.backfill;

import com.dataark.server.common.api.ApiException;
import com.dataark.server.task.spec.TableRouteSpec;
import com.dataark.server.task.spec.TaskSpecDocument;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * 补数侧的 ETL 安全护栏（P3）。
 *
 * <p>三处入口共用同一套判定：**创建 / 启动 / 重试**。写成纯函数是为了能被单测直接钉住，
 * 而不是散落在服务方法里靠人工检查。
 *
 * <p>判定依据（2026-12-11 评审确认的两项决策）：
 * <ol>
 *   <li><b>ETL 任务本期禁止"临时选择部分输出字段"补数</b>——计算列与字段映射是一个整体，
 *       只补一部分会留下另一部分旧值；非 ETL 旧任务的部分列补数能力**保持不变**。</li>
 *   <li><b>ETL 与 Doris {@code partial_columns} 组合禁止</b>——两者叠加时"哪一列归谁写"无法确定。</li>
 *   <li><b>ETL 与共享目标表补数禁止</b>——补数只增不删，且 filter 语义会让"哪行该存在"依赖规则，
 *       规则一改就与对方任务互相污染。</li>
 *   <li><b>行过滤任务禁止与实时同步并发</b>——实测"行跨出 filter 会删除目标行"，
 *       补数与实时同跑时无法判断删除与写入的先后。</li>
 * </ol>
 */
public final class EtlBackfillGuard {

    private EtlBackfillGuard() {
    }

    /**
     * 创建补数前的完整判定。
     *
     * @param document        绑定的任务版本快照
     * @param route           该表的映射与 ETL 配置
     * @param requestColumns  请求里显式指定的列（为空表示"按任务配置"）
     * @param realtimeRunning 该任务当前是否有活跃的实时 run
     * @param sharedConflicts 目标表与其它任务的共享冲突（由 TaskService 计算）
     */
    public static void checkCreate(TaskSpecDocument document, TableRouteSpec route,
                                   List<String> requestColumns, boolean realtimeRunning,
                                   List<String> sharedConflicts) {
        if (!document.etlEnabled()) {
            // 非 ETL 旧任务：完全保持原有行为，一条都不拦
            return;
        }
        boolean routeHasEtl = route.hasEtl();
        if (!routeHasEtl) {
            return;
        }
        if (document.partialColumnUpdate()) {
            throw ApiException.badRequest(
                    "该任务同时启用了「数据转换（ETL）」与「部分列更新（partial_columns）」："
                            + "两者叠加时无法确定每一列由谁维护，本期禁止该组合的补数。"
                            + "请先关闭部分列更新，或改用不带 ETL 的任务");
        }
        if (requestColumns != null && !requestColumns.isEmpty()) {
            Set<String> requested = new TreeSet<>(requestColumns);
            Set<String> configured = new TreeSet<>(route.columns().stream()
                    .map(column -> column.sourceColumn()).collect(Collectors.toSet()));
            if (!requested.equals(configured)) {
                throw ApiException.badRequest(
                        "ETL 任务不支持补数时临时选择输出字段（本期禁止）：补数必须按任务完整的字段映射"
                                + "与计算列定义执行，否则未选的列会保留旧值，且计算列可能依赖被省略的列。"
                                + "请按任务配置补数（" + configured + "），或另建一个不带 ETL 的任务做局部补数");
            }
        }
        if (!sharedConflicts.isEmpty()) {
            throw ApiException.conflict(
                    "该任务启用了数据转换（ETL），但目标表与其它任务存在共享写入："
                            + String.join("；", sharedConflicts)
                            + "。ETL 补数会按计算列覆盖目标列，可能与对方任务维护的值互相覆盖；"
                            + "本期禁止该配置的补数，请改用独占目标表");
        }
        if (route.etl().filter() != null && realtimeRunning) {
            throw ApiException.conflict(
                    "该表启用了行过滤，且任务正在实时同步：实测行跨出过滤条件时目标行会被删除，"
                            + "补数与实时同跑时无法保证最终一致。请先按受控编排"
                            + "（停止实时并生成保存点 → 补数 → 从保存点恢复）执行");
        }
    }

    /** 启动/重试时必须重新判定：入队到真正执行之间，实时任务可能已经被拉起。 */
    public static void checkLaunch(TaskSpecDocument document, TableRouteSpec route,
                                   boolean realtimeRunning, List<String> sharedConflicts) {
        checkCreate(document, route, List.of(), realtimeRunning, sharedConflicts);
    }
}
