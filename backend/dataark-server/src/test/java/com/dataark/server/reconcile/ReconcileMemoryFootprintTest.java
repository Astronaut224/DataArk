package com.dataark.server.reconcile;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 核对阶段的内存足迹实测（B34 配套，用于容量规划）。
 *
 * <p>为什么需要这个：核对的实现是「两侧各扫一次，把**全部行**（键文本 + 行哈希 + 全部列值）
 * 装进内存再做集合比对」（见 {@link ReconcileService} 与 {@link JdbcReconcileRowSource}）。
 * 因此核对的内存峰值由 {@code maxKeys} 线性决定，而不是常量 ——
 * 配置 JVM 堆时必须知道「每个键占多少字节」，否则只能靠猜。
 *
 * <p>这里**按真实结构**复现：两个 {@code List<ScannedRow>} + 两个 {@code HashMap}
 * （与 {@code ReconcileService.indexBy} 一致），用真实 JVM 测量堆增量。
 * 测出的是「实测常量」，换算公式见 {@code docs/SIZING.md}。
 *
 * <p>断言只做**宽松上界**：具体字节数随 JVM/字符串实现浮动，但若结构回归
 * （例如把整批数据多留一份、或不再只存必要字段），这里会明显超标并失败。
 */
class ReconcileMemoryFootprintTest {

    /** 每侧行数：足够大以摊掉噪声，又不至于在测试 JVM 里触发 GC 抖动。 */
    private static final int ROWS = 100_000;

    /** 代表性列宽：10 列，值长约 10 字符（贴近订单类宽表的中位数）。 */
    private static final int COLUMNS = 10;
    private static final int VALUE_CHARS = 10;

    @Test
    @DisplayName("实测每个核对键的内存开销，作为 JVM 堆容量规划依据")
    void measuresPerKeyFootprint() {
        // 预热一轮：避免 JIT/常量池首次分配把测量拉高
        build(10_000);
        System.gc();
        sleep();

        long before = usedHeap();
        Holder holder = build(ROWS);
        long after = usedHeap();
        long bytesPerKey = Math.max(1, (after - before) / ROWS);

        // 防止 JIT 把 holder 优化掉：真实使用一次
        assertThat(holder.sourceMap().size()).isEqualTo(ROWS);
        assertThat(holder.sinkMap().size()).isEqualTo(ROWS);

        System.out.printf(
                "[memory] 核对每键开销 ≈ %d B/键（%d 列、值长约 %d 字符，两侧合计）%n",
                bytesPerKey, COLUMNS, VALUE_CHARS);
        System.out.printf(
                "[memory] 按此常量：maxKeys=5万 ≈ %d MB，maxKeys=50万 ≈ %d MB（JVM 堆下限，另需余量）%n",
                bytesPerKey * 50_000L / 1024 / 1024, bytesPerKey * 500_000L / 1024 / 1024);

        // 宽松上界：真实结构约 1KB 量级；若超过 4KB/键说明结构发生了显著退化
        assertThat(bytesPerKey)
                .as("每键内存开销（两侧合计），用于 SIZING 公式")
                .isBetween(200L, 4096L);
    }

    /** 与 ReconcileService 运行时一致的结构：两侧列表 + 两侧索引。 */
    private record Holder(
            List<ReconcileRowSource.ScannedRow> sourceRows,
            List<ReconcileRowSource.ScannedRow> sinkRows,
            Map<String, ReconcileRowSource.ScannedRow> sourceMap,
            Map<String, ReconcileRowSource.ScannedRow> sinkMap) {
    }

    private static Holder build(int rows) {
        List<ReconcileRowSource.ScannedRow> sourceRows = new ArrayList<>(rows);
        List<ReconcileRowSource.ScannedRow> sinkRows = new ArrayList<>(rows);
        for (int index = 0; index < rows; index++) {
            String keyText = "1=" + index;
            String hash = "0123456789abcdef";
            List<String> values = valuesOf(index);
            sourceRows.add(new ReconcileRowSource.ScannedRow(keyText, hash, values));
            // 目标端另建一份等价对象：真实运行时两侧是独立扫描出来的对象
            sinkRows.add(new ReconcileRowSource.ScannedRow(keyText, hash, List.copyOf(values)));
        }
        return new Holder(sourceRows, sinkRows, indexBy(sourceRows), indexBy(sinkRows));
    }

    private static List<String> valuesOf(int index) {
        List<String> values = new ArrayList<>(COLUMNS);
        String seed = String.format("%010d", index);
        for (int column = 0; column < COLUMNS; column++) {
            values.add(column == 0 ? seed : "v" + seed);
        }
        return List.copyOf(values);
    }

    /** 与 ReconcileService.indexBy 同构（HashMap + 相同初始容量）。 */
    private static Map<String, ReconcileRowSource.ScannedRow> indexBy(
            List<ReconcileRowSource.ScannedRow> rows) {
        Map<String, ReconcileRowSource.ScannedRow> map = new HashMap<>(Math.max(16, rows.size()));
        for (ReconcileRowSource.ScannedRow row : rows) {
            map.put(row.keyText(), row);
        }
        return map;
    }

    private static long usedHeap() {
        Runtime runtime = Runtime.getRuntime();
        return runtime.totalMemory() - runtime.freeMemory();
    }

    private static void sleep() {
        try {
            Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
