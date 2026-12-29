package com.dataark.server.task.etl.dto;

import com.dataark.server.task.etl.EtlConfigValidator;
import com.dataark.server.task.spec.TableRouteSpec;
import java.util.List;

/**
 * 表级编辑方式转换结果。
 *
 * <p>{@code problems} 非空表示转换被阻止，此时界面**不得**应用 {@code route}；
 * 前端只能展示问题并保留原配置。{@code route} 在目标模式下的 {@code etl} 已包含
 * 目标输入模式需要的字段（SQL→构建器会清掉 SQL 原文）。
 *
 * @param route         转换后的路由候选（失败时可能为 {@code null}）
 * @param normalizedSql 服务端规范化 SQL（SQL 模式可用；构建器模式可能为空）
 * @param problems      阻止转换的问题，或目标模式下 SQL 编译发现的问题
 */
public record EtlConvertResponse(
        TableRouteSpec route,
        String normalizedSql,
        List<EtlConfigValidator.Problem> problems) {
}
