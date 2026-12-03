package com.dataark.server.reconcile.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * 发起核对。
 *
 * @param tableName       源表裸名（必须在任务的同步表里）
 * @param keyColumns      组合键（**目标列名**，必须都在字段映射里）
 * @param comparedColumns 参与比对的列（目标列名，留空 = 全部映射列）
 * @param rangeMode       范围模式：TIME / KEY；与 rangeColumn/rangeStart/rangeEnd 一起用于「月/日」核对
 * @param maxKeys         单侧最多扫描的键数，超出即截断（结论标记不完整）
 * @param sampleLimit     每类差异最多保留多少条可复现样本
 * @param shards          分片数（B21）：>1 时必须给 rangeColumn；单片上限仍是 maxKeys，
 *                        因此有效容量 = shards × maxKeys。不给 = 1（等同旧的单次全表核对）
 */
public record CreateReconcileRequest(
        @NotBlank(message = "必须指定核对表") String tableName,
        @NotEmpty(message = "必须指定组合键列") @Size(max = 8, message = "组合键最多 8 列") List<String> keyColumns,
        List<String> comparedColumns,
        String rangeMode,
        String rangeColumn,
        String rangeStart,
        String rangeEnd,
        Integer maxKeys,
        Integer sampleLimit,
        Integer shards) {
}
