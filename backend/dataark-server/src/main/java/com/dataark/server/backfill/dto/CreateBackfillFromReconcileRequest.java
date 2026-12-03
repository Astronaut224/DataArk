package com.dataark.server.backfill.dto;

import jakarta.validation.constraints.NotBlank;
import java.util.List;

/**
 * 按核对差异发起补数（B20 补数联动）。
 *
 * @param reconcileJobId 来源核对作业（必须属于同一任务）
 * @param kinds          要补的差异类型，默认 MISSING + FIELD；EXTRA 不可通过补数修复
 * @param batchSize      每批行数（可选，沿用补数默认值）
 */
public record CreateBackfillFromReconcileRequest(
        @NotBlank(message = "必须指定核对作业") String reconcileJobId,
        List<String> kinds,
        Integer batchSize) {
}
