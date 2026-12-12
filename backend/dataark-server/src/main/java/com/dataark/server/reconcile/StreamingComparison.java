package com.dataark.server.reconcile;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 流式核对引擎：一趟扫目标端建紧凑索引，再一趟扫源端边比边算，只保留「样本级」的行值。
 *
 * <p>为什么需要它（S2 内存专项的结论）：原来的实现是「两侧各扫一次→把**全部行**
 * （键文本 + 行哈希 + 全部列值）装进两个 {@code List} 与两个 {@code HashMap}→再比对」，
 * 单片段 50 万键时常驻约 600 MiB，两个核对作业并发就超过 1 GiB，
 * 且这部分内存只是**中间态**，作业结束后立刻变成垃圾——GC 后存活集回到 40 MiB 量级
 * （实测：RSS 2678 MiB → 852 MiB，存活集 1372 MiB → 49 MiB）。
 * 也就是说：不是泄漏，而是「一次性加载」把堆顶上去了。
 *
 * <p>本引擎的语义与原实现**逐项对齐**（同一键集合、同一计数、同样本上限），区别只在存储：
 * <ul>
 *   <li>目标端：只保留「键文本 → 行哈希」的紧凑索引（{@link CompactKeyIndex}）；</li>
 *   <li>源端：只在当前行上停留，不保留整表；键在 SQL 里已 {@code ORDER BY} 主键，
 *       所以重复键必然相邻，用「上一行键」即可精确去重（不需要额外的去重集合）；</li>
 *   <li>样本：缺失行的源端值当场就有；多余行/字段差异的**目标端值**只在「真的存在差异」时
 *       再扫一次目标端补齐——全表一致（最常见情况）不付这次扫描的代价。</li>
 * </ul>
 *
 * <p>线程模型：单线程使用（一个分片一个实例）。
 */
final class StreamingComparison {

    /** 各类样本的候选（数量受 sampleLimit 限制，因此是有界的）。 */
    private enum Kind {
        MISSING, EXTRA, FIELD
    }

    private final List<String> comparedColumns;
    private final int sampleLimit;

    private final CompactKeyIndex sinkIndex = new CompactKeyIndex(1 << 12);
    private int sinkKeys;
    private int sinkDuplicates;

    private int sourceKeys;
    private int sourceDuplicates;
    private String sourcePreviousKey;

    private long missingKeys;
    private long extraKeys;
    private long fieldDiffs;

    private final List<Candidate> missing = new ArrayList<>();
    private final List<Candidate> extra = new ArrayList<>();
    private final List<Candidate> field = new ArrayList<>();

    /** 详情补齐阶段：还差目标端值的键（有界，≤ 2×sampleLimit）。 */
    private final Map<String, Candidate> awaitingSinkDetail = new HashMap<>();
    private final Set<String> detailKeys = new HashSet<>();
    private boolean sinkDetailCaptured;

    StreamingComparison(List<String> comparedColumns, int sampleLimit) {
        this.comparedColumns = List.copyOf(comparedColumns);
        this.sampleLimit = Math.max(0, sampleLimit);
    }

    // ------------------------------------------------------------------ 第一阶段：目标端

    /** 目标端一行（必须按主键升序传入，SQL 已 ORDER BY）。 */
    void sinkRow(ReconcileRowSource.ScannedRow row) {
        boolean fresh = sinkIndex.put(row.keyText(), row.hash());
        if (fresh) {
            sinkKeys++;
        } else {
            // 重复键（用户把非唯一列当键）：原实现是 map「后写覆盖」，这里保留最后一次写入
            sinkDuplicates++;
        }
    }

    // ------------------------------------------------------------------ 第二阶段：源端

    /** 源端一行（必须按主键升序传入）。 */
    void sourceRow(ReconcileRowSource.ScannedRow row) {
        String key = row.keyText();
        if (sourcePreviousKey != null && sourcePreviousKey.equals(key)) {
            // 相邻重复键：只算一次（与「键集合」语义一致）
            sourceDuplicates++;
            return;
        }
        sourcePreviousKey = key;
        sourceKeys++;

        if (!sinkIndex.containsKey(key)) {
            missingKeys++;
            if (missing.size() < sampleLimit) {
                missing.add(new Candidate(Kind.MISSING, key, row.values(), null));
            }
            return;
        }
        sinkIndex.markMatched(key);
        String sinkHash = sinkIndex.hashOf(key);
        if (sinkHash == null || !sinkHash.equals(row.hash())) {
            fieldDiffs++;
            if (field.size() < sampleLimit) {
                Candidate candidate = new Candidate(Kind.FIELD, key, row.values(), null);
                field.add(candidate);
                awaitingSinkDetail.put(key, candidate);
                detailKeys.add(key);
            }
        }
    }

    // ------------------------------------------------------------------ 收尾

    /**
     * 结束比对，产出计数与「还差目标端值」的键集合。
     *
     * @return 结果；其中 {@link Outcome#detailKeys()} 非空表示需要用目标端补齐样本值
     */
    Outcome finish() {
        sinkIndex.forEach((key, rowHash, matched) -> {
            if (!matched) {
                extraKeys++;
                if (extra.size() < sampleLimit) {
                    Candidate candidate = new Candidate(Kind.EXTRA, key, null, null);
                    extra.add(candidate);
                    awaitingSinkDetail.put(key, candidate);
                    detailKeys.add(key);
                }
            }
        });
        return new Outcome(sourceKeys, sinkKeys, missingKeys, extraKeys, fieldDiffs,
                List.copyOf(detailKeys), sourceDuplicates, sinkDuplicates);
    }

    /** 目标端详情补齐扫描：把样本需要的行值填进去。返回 true 表示已全部收齐（可提前结束）。 */
    boolean sinkDetailRow(ReconcileRowSource.ScannedRow row) {
        Candidate candidate = awaitingSinkDetail.remove(row.keyText());
        if (candidate == null) {
            return awaitingSinkDetail.isEmpty();
        }
        candidate.sinkValues = row.values();
        return awaitingSinkDetail.isEmpty();
    }

    /** 是否需要第二次目标端扫描。 */
    boolean needsSinkDetail() {
        return !sinkDetailCaptured && !awaitingSinkDetail.isEmpty();
    }

    void markSinkDetailDone() {
        sinkDetailCaptured = true;
    }

    /** 按「缺失 → 多余 → 字段差异（按列顺序）」组装样本，总数不超过 sampleLimit。 */
    List<ReconcileDiffRecord> toDiffRecords(Instant now) {
        List<ReconcileDiffRecord> diffs = new ArrayList<>(Math.min(sampleLimit, 16));
        for (Candidate candidate : missing) {
            if (diffs.size() >= sampleLimit) {
                return List.copyOf(diffs);
            }
            diffs.add(new ReconcileDiffRecord(0, null, ReconcileKind.MISSING, candidate.keyText, null,
                    ReconcileService.valuesText(candidate.sourceValues), null, now));
        }
        for (Candidate candidate : extra) {
            if (diffs.size() >= sampleLimit) {
                return List.copyOf(diffs);
            }
            diffs.add(new ReconcileDiffRecord(0, null, ReconcileKind.EXTRA, candidate.keyText, null,
                    null, ReconcileService.valuesText(candidate.sinkValues), now));
        }
        for (Candidate candidate : field) {
            if (diffs.size() >= sampleLimit) {
                return List.copyOf(diffs);
            }
            if (candidate.sourceValues == null || candidate.sinkValues == null) {
                // 极端情况（目标端两次扫描之间数据被改）：宁可少给一列明细，也不编造值
                continue;
            }
            for (int index = 0; index < comparedColumns.size() && diffs.size() < sampleLimit; index++) {
                String sourceValue = ReconcileService.valueAt(candidate.sourceValues, index);
                String sinkValue = ReconcileService.valueAt(candidate.sinkValues, index);
                if (!java.util.Objects.equals(sourceValue, sinkValue)) {
                    diffs.add(new ReconcileDiffRecord(0, null, ReconcileKind.FIELD, candidate.keyText,
                            comparedColumns.get(index), sourceValue, sinkValue, now));
                }
            }
        }
        return List.copyOf(diffs);
    }

    ReconcileService.Comparison toComparison(Instant now) {
        return new ReconcileService.Comparison(sourceKeys, sinkKeys, missingKeys, extraKeys, fieldDiffs,
                toDiffRecords(now));
    }

    /** 样本候选（可变：目标端值在第二次扫描时补上）。 */
    private static final class Candidate {
        private final Kind kind;
        private final String keyText;
        private final List<String> sourceValues;
        private List<String> sinkValues;

        private Candidate(Kind kind, String keyText, List<String> sourceValues, List<String> sinkValues) {
            this.kind = kind;
            this.keyText = keyText;
            this.sourceValues = sourceValues;
            this.sinkValues = sinkValues;
        }
    }

    /**
     * 比对结果摘要。
     *
     * @param detailKeys 需要用目标端补齐样本值的键（有界）
     * @param sourceDuplicates 源端重复键数（用户把非唯一列当键时会出现，计入日志便于排障）
     * @param sinkDuplicates 目标端重复键数
     */
    record Outcome(long sourceKeys, long sinkKeys, long missingKeys, long extraKeys, long fieldDiffs,
                   List<String> detailKeys, int sourceDuplicates, int sinkDuplicates) {
    }
}
