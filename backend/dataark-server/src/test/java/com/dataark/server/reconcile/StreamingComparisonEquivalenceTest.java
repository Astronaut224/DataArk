package com.dataark.server.reconcile;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 流式比对（{@link StreamingComparison}）与列表比对（{@link ReconcileService#compare}）的**等价性**。
 *
 * <p>为什么必须有这个测试：S2 内存专项把核对主流程改成「流式 + 紧凑索引」后，
 * 系统里同时存在两条比对路径（生产走流式，替身/桩走列表）。两条路径只要有一处计数不一致，
 * 就会出现「测试绿、真机结论不同」的分裂——这比内存问题更难查。
 *
 * <p>因此这里用**同一份数据**分别喂两条路径，逐字段比较结论。
 */
class StreamingComparisonEquivalenceTest {

    private static final List<String> KEYS = List.of("id");
    private static final List<String> COMPARED = List.of("id", "qty", "note");

    private static ReconcileRowSource.ScannedRow row(long id, String qty, String note) {
        List<String> values = new ArrayList<>();
        values.add(String.valueOf(id));
        values.add(qty);
        values.add(note);
        return JdbcReconcileRowSource.toRow(List.of(String.valueOf(id)), values);
    }

    private static List<ReconcileRowSource.ScannedRow> ordered(ReconcileRowSource.ScannedRow... rows) {
        List<ReconcileRowSource.ScannedRow> list = new ArrayList<>(List.of(rows));
        list.sort(java.util.Comparator.comparing(ReconcileRowSource.ScannedRow::keyText));
        return list;
    }

    private static StreamingComparison.Outcome runStreaming(
            List<ReconcileRowSource.ScannedRow> source,
            List<ReconcileRowSource.ScannedRow> sink,
            int sampleLimit) {
        StreamingComparison engine = new StreamingComparison(COMPARED, sampleLimit);
        sink.forEach(engine::sinkRow);
        source.forEach(engine::sourceRow);
        return engine.finish();
    }

    private static String describe(ReconcileService.Comparison comparison) {
        return comparison.sourceKeys() + "/" + comparison.sinkKeys() + "/" + comparison.missingKeys()
                + "/" + comparison.extraKeys() + "/" + comparison.fieldDiffs();
    }

    @Test
    @DisplayName("两侧完全一致：两条路径的计数与样本完全为空")
    void identicalSides() {
        List<ReconcileRowSource.ScannedRow> source = ordered(
                row(1, "10", "a"), row(2, "20", "b"), row(3, "30", "c"));
        List<ReconcileRowSource.ScannedRow> sink = ordered(
                row(1, "10", "a"), row(2, "20", "b"), row(3, "30", "c"));

        ReconcileService.Comparison list = ReconcileService.compare(source, sink, KEYS, COMPARED, 10);
        StreamingComparison.Outcome streamedOutcome = runStreaming(source, sink, 10);
        StreamingComparison engine = new StreamingComparison(COMPARED, 10);
        sink.forEach(engine::sinkRow);
        source.forEach(engine::sourceRow);
        engine.finish();
        ReconcileService.Comparison streamed = engine.toComparison(Instant.now());

        assertThat(describe(streamed)).isEqualTo(describe(list)).isEqualTo("3/3/0/0/0");
        assertThat(streamed.diffs()).isEmpty();
        assertThat(list.diffs()).isEmpty();
        assertThat(streamedOutcome.detailKeys()).isEmpty();
    }

    @Test
    @DisplayName("缺失 + 多余 + 字段差异：计数一致，且样本内容与原实现一致")
    void mixedDifferences() {
        List<ReconcileRowSource.ScannedRow> source = ordered(
                row(1, "10", "a"), row(2, "20", "b"), row(4, "40", "d"));
        List<ReconcileRowSource.ScannedRow> sink = ordered(
                row(1, "10", "a"), row(2, "99", "b"), row(3, "30", "c"));

        ReconcileService.Comparison list = ReconcileService.compare(source, sink, KEYS, COMPARED, 10);

        StreamingComparison engine = new StreamingComparison(COMPARED, 10);
        sink.forEach(engine::sinkRow);
        source.forEach(engine::sourceRow);
        engine.finish();
        // 多余行与字段差异需要目标端行值：用第二次扫描补齐（生产里就是再扫一次目标端）
        sink.forEach(engine::sinkDetailRow);
        engine.markSinkDetailDone();
        ReconcileService.Comparison streamed = engine.toComparison(Instant.now());

        assertThat(describe(streamed)).isEqualTo(describe(list)).isEqualTo("3/3/1/1/1");
        assertThat(streamed.diffs()).hasSameSizeAs(list.diffs());
        // 缺失/多余的键必须一致（顺序：缺失 → 多余 → 字段差异）
        assertThat(streamed.diffs()).extracting(ReconcileDiffRecord::kind)
                .containsExactlyElementsOf(list.diffs().stream().map(ReconcileDiffRecord::kind).toList());
        assertThat(streamed.diffs()).extracting(ReconcileDiffRecord::keyValue)
                .containsExactlyElementsOf(list.diffs().stream().map(ReconcileDiffRecord::keyValue).toList());
    }

    @Test
    @DisplayName("样本上限：两侧都只保留 sampleLimit 条，但计数仍是完整的")
    void sampleLimitKeepsCountsComplete() {
        List<ReconcileRowSource.ScannedRow> source = new ArrayList<>();
        for (int id = 1; id <= 50; id++) {
            source.add(row(id, "1", "x"));
        }
        List<ReconcileRowSource.ScannedRow> sink = List.of();

        ReconcileService.Comparison list = ReconcileService.compare(source, sink, KEYS, COMPARED, 5);
        StreamingComparison engine = new StreamingComparison(COMPARED, 5);
        sink.forEach(engine::sinkRow);
        source.forEach(engine::sourceRow);
        engine.finish();
        ReconcileService.Comparison streamed = engine.toComparison(Instant.now());

        assertThat(describe(streamed)).isEqualTo(describe(list)).isEqualTo("50/0/50/0/0");
        assertThat(streamed.diffs()).hasSize(5);
    }

    @Test
    @DisplayName("重复键按「键集合」语义只算一次（源端两行同键不会把缺失算成两次）")
    void duplicateKeysCountOnce() {
        List<ReconcileRowSource.ScannedRow> source = ordered(
                row(1, "10", "a"), row(1, "10", "a"));
        List<ReconcileRowSource.ScannedRow> sink = List.of();

        StreamingComparison engine = new StreamingComparison(COMPARED, 10);
        sink.forEach(engine::sinkRow);
        source.forEach(engine::sourceRow);
        StreamingComparison.Outcome outcome = engine.finish();

        assertThat(outcome.sourceKeys()).isEqualTo(1);
        assertThat(outcome.missingKeys()).isEqualTo(1);
        assertThat(outcome.sourceDuplicates()).isEqualTo(1);
    }

    @Test
    @DisplayName("紧凑索引：扩容后仍能命中既有键，且能区分「已匹配」与「多余」")
    void compactIndexGrowsAndTracksMatch() {
        CompactKeyIndex index = new CompactKeyIndex(4);
        for (int id = 0; id < 5000; id++) {
            assertThat(index.put("1=" + id, "hash-" + id)).isTrue();
        }
        assertThat(index.size()).isEqualTo(5000);
        assertThat(index.put("1=42", "hash-42-overwritten")).isFalse();
        assertThat(index.hashOf("1=42")).isEqualTo("hash-42-overwritten");

        index.markMatched("1=7");
        assertThat(index.isMatched("1=7")).isTrue();
        assertThat(index.isMatched("1=8")).isFalse();
        assertThat(index.containsKey("1=4999")).isTrue();
        assertThat(index.containsKey("1=5000")).isFalse();
    }
}
