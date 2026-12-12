package com.dataark.server.reconcile;

/**
 * 「流式扫描」能力：读取实现若能边读边交行（而不是把整表装进 List），就实现这个接口。
 *
 * <p>为什么单独一个接口而不是直接改 {@link ReconcileRowSource}：
 * <ul>
 *   <li>核对调用方要能**按能力选择**路径：真实实现走流式，测试替身（只提供
 *       {@code scan()} 的桩）继续走「先物化再比对」的旧路径，两者共用同一套计数语义，
 *       不会因为改造把既有验收用例全部推倒；</li>
 *   <li>接口保持窄：只有「能不能流式」这一个增量信息，避免把 JDBC 细节漏到调用方。</li>
 * </ul>
 *
 * <p>约定：行按主键升序回调（SQL 必须带 {@code ORDER BY}）；回调里的 {@link ScannedRow}
 * 只在回调期间有效，**调用方不得长期持有**——这正是省掉整表常驻的关键。
 */
public interface StreamingReconcileRowSource extends ReconcileRowSource {

    /**
     * 流式扫描一侧数据。
     *
     * @param request  扫描参数
     * @param consumer 行消费者；返回 {@code false} 表示「后面不需要了」，实现应尽快停止
     * @return 是否因为达到 {@code maxKeys} 而截断（true 表示**核对不完整**）
     */
    boolean scanInto(ScanRequest request, RowConsumer consumer);

    /** 行消费者。 */
    interface RowConsumer {
        /**
         * @return false 表示调用方已收齐所需数据，可以提前结束扫描
         */
        boolean accept(ScannedRow row);
    }
}
