package com.dataark.server.query.dto;

/**
 * 结果集的一列。
 *
 * @param name 列名（或别名）
 * @param type 数据库类型原文（如 {@code BIGINT}、{@code decimalv3(12,2)}），前端用于展示
 */
public record QueryColumn(String name, String type) {
}
