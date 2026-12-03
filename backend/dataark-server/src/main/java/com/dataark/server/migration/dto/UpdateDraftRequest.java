package com.dataark.server.migration.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * 用编辑后的表映射重算迁移草稿（V0.3.0）。
 *
 * <p>为什么需要这个接口：草稿原本是解析 Kettle 时一次性产出的，
 * 用户发现"目标表没识别出来"只能放弃这份报告、手工去建任务——
 * 等于把解析结果白扔了。这里允许把人工修正写回草稿。
 *
 * <p>刻意**不改 report**：原始解析结果必须保留，否则事后无法回答
 * "这份 Kettle 到底哪一步没自动迁过去"。
 *
 * @param tables 完整的目标映射列表（不是增量补丁：整体替换可避免"改了一部分"的歧义）
 */
public record UpdateDraftRequest(@NotEmpty @Valid List<TableMappingInput> tables) {

    /** 单表映射输入。 */
    public record TableMappingInput(
            @Size(max = 256) String sourceTable,
            @Size(max = 256) String sinkTable,
            @Valid List<ColumnMappingInput> columns) {
    }

    /** 单列映射输入。 */
    public record ColumnMappingInput(
            @Size(max = 128) String sourceColumn,
            @Size(max = 128) String sinkColumn) {
    }
}
