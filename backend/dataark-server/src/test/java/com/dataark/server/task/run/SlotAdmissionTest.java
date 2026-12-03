package com.dataark.server.task.run;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 提交准入判定测试（B01）。
 *
 * <p>覆盖三层约束：集群空闲 slot、平台预算剩余、本次需要的并行度。
 */
class SlotAdmissionTest {

    @Test
    @DisplayName("容量足够：允许立即提交")
    void admitsWhenCapacityAvailable() {
        SlotAdmission admission = SlotAdmission.evaluate(2, 4, Integer.MAX_VALUE);

        assertThat(admission.admitted()).isTrue();
        assertThat(admission.reason()).contains("满足");
    }

    @Test
    @DisplayName("单 slot 场景：需要 1 个但可用 0 个 → 排队，原因含具体数字")
    void queuesWhenNoSlot() {
        SlotAdmission admission = SlotAdmission.evaluate(1, 0, Integer.MAX_VALUE);

        assertThat(admission.admitted()).isFalse();
        assertThat(admission.reason()).contains("需要 1 个").contains("可用 0 个");
    }

    @Test
    @DisplayName("并行度大于集群空闲 slot → 排队（不是失败）")
    void queuesWhenParallelismExceedsAvailable() {
        SlotAdmission admission = SlotAdmission.evaluate(4, 2, Integer.MAX_VALUE);

        assertThat(admission.admitted()).isFalse();
        assertThat(admission.reason()).contains("不足");
    }

    @Test
    @DisplayName("平台预算不足时即使集群有空也排队，并说明是配额问题")
    void queuesWhenBudgetExceeded() {
        SlotAdmission admission = SlotAdmission.evaluate(2, 10, 1);

        assertThat(admission.admitted()).isFalse();
        assertThat(admission.reason()).contains("配额");
    }

    @Test
    @DisplayName("恰好等于可用量时可以提交（边界）")
    void admitsAtExactBoundary() {
        assertThat(SlotAdmission.evaluate(3, 3, 3).admitted()).isTrue();
    }

    @Test
    @DisplayName("并行度非法时不提交")
    void rejectsInvalidParallelism() {
        SlotAdmission admission = SlotAdmission.evaluate(0, 10, Integer.MAX_VALUE);

        assertThat(admission.admitted()).isFalse();
        assertThat(admission.reason()).contains("并行度");
    }

    // ------------------------------------------------------------------ B16 内存维度

    @Test
    @DisplayName("B16：slot 够但内存余量低于下限 → 拒绝，且原因说明是内存而不是 slot")
    void rejectsWhenMemoryBelowFloor() {
        SlotAdmission admission = SlotAdmission.evaluateWithMemory(4, 8, Integer.MAX_VALUE, 300, 512);

        assertThat(admission.admitted()).isFalse();
        assertThat(admission.reason())
                .contains("内存余量不足")
                .contains("300")
                .contains("512")
                // 必须让人明白 slot 是够的，否则会去调并行度而不是等资源
                .contains("slot 本身够用");
    }

    @Test
    @DisplayName("B16：内存余量充足 → 准入，原因里带上实测余量")
    void admitsWhenMemorySufficient() {
        SlotAdmission admission = SlotAdmission.evaluateWithMemory(4, 8, Integer.MAX_VALUE, 4096, 512);

        assertThat(admission.admitted()).isTrue();
        assertThat(admission.reason()).contains("4096 MiB");
    }

    @Test
    @DisplayName("B16：内存取不到（-1）时不影响 slot 判定——降级而不是拒绝")
    void unknownMemoryFallsBackToSlots() {
        // 取不到内存信息时如果直接拒绝，/taskmanagers 临时不可用就会让整个平台停摆
        SlotAdmission admission = SlotAdmission.evaluateWithMemory(4, 8, Integer.MAX_VALUE, -1, 512);
        assertThat(admission.admitted()).isTrue();

        // 下限配 0 表示不按内存限制
        SlotAdmission unlimited = SlotAdmission.evaluateWithMemory(4, 8, Integer.MAX_VALUE, 1, 0);
        assertThat(unlimited.admitted()).isTrue();
    }

    @Test
    @DisplayName("B16：slot 不足时不因内存充足而放行（两个维度都要满足）")
    void bothDimensionsRequired() {
        SlotAdmission admission = SlotAdmission.evaluateWithMemory(8, 2, Integer.MAX_VALUE, 65536, 512);
        assertThat(admission.admitted()).isFalse();
        assertThat(admission.reason()).contains("集群 slot 不足");
    }
}
