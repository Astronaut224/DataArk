package com.dataark.server.repair;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 多余键修复的复核扫描上限。
 *
 * <p>现场 2026-12-04：表只有 3.5 万行、多余键 19 个，点「修复多余键（删除）」却被拒：
 * 「复核时扫描达到上限（1000 个键）：键集合不完整，不能删」——因为复核用了全局默认 1000，
 * 而不是核对作业自己设的 260000。上限的本意是限制"一次删多少个键"，不是"一次扫多少行"。
 */
class RepairServiceRescanCapTest {

    @Test
    @DisplayName("核对作业上限更大时用它：大表才能复核出完整的键集")
    void prefersJobCap() {
        assertThat(RepairService.rescanCap(260_000, 1_000)).isEqualTo(260_000);
    }

    @Test
    @DisplayName("核对作业上限更小时退回全局默认（不因作业设置而放宽删除规模）")
    void fallsBackToGlobalDefault() {
        assertThat(RepairService.rescanCap(1_000, 50_000)).isEqualTo(50_000);
    }

    @Test
    @DisplayName("作业缺省上限（0）时用全局默认")
    void usesFallbackWhenJobCapMissing() {
        assertThat(RepairService.rescanCap(0, 1_000)).isEqualTo(1_000);
    }
}
