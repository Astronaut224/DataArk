package com.dataark.server.common.audit.dto;

/**
 * 一条审计记录（B11）。
 *
 * <p>{@code actor} 语义见 ADR-0021：登录用户名 / {@code system}（后台动作）/
 * {@code anonymous}（鉴权关闭的测试环境）。
 *
 * @param id         自增主键，可用于稳定排序与定位
 * @param actor      操作者
 * @param action     动作（如 DATASOURCE_CREATE）
 * @param objectType 对象类型（如 datasource）
 * @param objectId   对象 id；用户账号类动作为用户 id
 * @param result     SUCCESS / FAILED
 * @param detail     可读细节（不含口令、密文、完整连接串）
 * @param createdAt  发生时刻（ISO-8601 UTC，前端按本地时区展示）
 */
public record AuditLogView(
        long id,
        String actor,
        String action,
        String objectType,
        String objectId,
        String result,
        String detail,
        String createdAt) {
}
