package com.dataark.server.common.audit.dto;

import java.util.List;

/**
 * 审计查询结果分页（B11）。
 *
 * <p>{@code total} 是**满足筛选条件的总条数**（与 {@code items} 长度无关），
 * 前端据此显示分页器。刻意不用「下一页是否有数据」这种隐式约定：
 * 审计页需要让用户一眼看到「总共命中多少条」。
 *
 * @param items 当前页记录（按时间倒序）
 * @param page  当前页码（从 1 开始）
 * @param size  每页条数
 * @param total 命中总数
 */
public record AuditLogPage(List<AuditLogView> items, int page, int size, long total) {

    public static AuditLogPage of(List<AuditLogView> items, int page, int size, long total) {
        return new AuditLogPage(items, page, size, total);
    }
}
