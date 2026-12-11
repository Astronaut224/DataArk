package com.dataark.server.reconcile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 核对遇 NULL 值。
 *
 * <p>现场 2026-12-04：4 片核对里 1 片失败，原因 `NullPointerException`，导致结论不完整
 * （已完成的 3 片其实 0 差异）。根因是组装扫描行时用了 {@code List.copyOf(values)}——
 * 它拒绝 null，而可空列的 NULL 是正常取值（{@code ValueNormalizer.normalize(null)} 返回 null）。
 */
class ReconcileNullValueTest {

    @Test
    @DisplayName("复现旧实现：List.copyOf 遇到 null 必抛 NPE（这就是分片失败的原因）")
    void listCopyOfRejectsNull() {
        List<String> withNull = new ArrayList<>(Arrays.asList("1", null));

        assertThatCode(() -> List.copyOf(withNull))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    @DisplayName("含 NULL 的行可以正常组装（旧实现 List.copyOf 会抛 NPE）")
    void rowWithNullValueDoesNotThrow() {
        List<String> values = new ArrayList<>(Arrays.asList("1", null, "abc"));

        assertThatCode(() -> JdbcReconcileRowSource.toRow(List.of("1"), values))
                .doesNotThrowAnyException();

        ReconcileRowSource.ScannedRow row = JdbcReconcileRowSource.toRow(List.of("1"), values);
        assertThat(row.values()).hasSize(3);
        assertThat(row.values().get(1)).isNull();
        assertThat(row.keyText()).isEqualTo("1=1");
    }

    @Test
    @DisplayName("键列本身为 NULL 时也要能出键文本，而不是崩掉")
    void nullKeyDoesNotThrow() {
        List<String> values = new ArrayList<>(Arrays.asList((String) null, "v"));

        assertThatCode(() -> JdbcReconcileRowSource.toRow(values.subList(0, 1), values))
                .doesNotThrowAnyException();
        // 2026-12-11 改为 \N 标记：原来用 "<null>" 会与**字面量字符串** "<null>" 撞车
        // （那样两个不同的键会被当成同一个键，核对会静默漏报）。
        assertThat(JdbcReconcileRowSource.toRow(values.subList(0, 1), values).keyText())
                .isEqualTo("1=\\N");
    }

    @Test
    @DisplayName("两侧同为 NULL 不算差异；NULL 与空串算差异")
    void nullSemanticsInCompare() {
        ReconcileRowSource.ScannedRow sourceNull = JdbcReconcileRowSource.toRow(
                List.of("1"), new ArrayList<>(Arrays.asList("1", null)));
        ReconcileRowSource.ScannedRow sinkNull = JdbcReconcileRowSource.toRow(
                List.of("1"), new ArrayList<>(Arrays.asList("1", null)));
        ReconcileRowSource.ScannedRow sinkEmpty = JdbcReconcileRowSource.toRow(
                List.of("1"), new ArrayList<>(Arrays.asList("1", "")));

        ReconcileService.Comparison same = ReconcileService.compare(
                List.of(sourceNull), List.of(sinkNull), List.of("id"), List.of("id", "name"), 100);
        assertThat(same.fieldDiffs()).isZero();
        assertThat(same.diffs()).isEmpty();

        ReconcileService.Comparison differ = ReconcileService.compare(
                List.of(sourceNull), List.of(sinkEmpty), List.of("id"), List.of("id", "name"), 100);
        assertThat(differ.fieldDiffs()).isEqualTo(1);
        assertThat(differ.diffs()).singleElement()
                .satisfies(diff -> {
                    assertThat(diff.kind()).isEqualTo(ReconcileKind.FIELD);
                    assertThat(diff.columnName()).isEqualTo("name");
                    assertThat(diff.sourceValue()).isNull();
                    assertThat(diff.sinkValue()).isEmpty();
                });
    }
}
