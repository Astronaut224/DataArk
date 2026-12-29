package com.dataark.server.task.flinksql.dto;

import java.util.List;

/**
 * Flink SQL 草稿校验响应。
 *
 * @param status      PASSED / FAILED / L4_UNAVAILABLE / UNVERIFIED
 * @param stages      静态与 L4 是否执行/通过
 * @param problems    结构化问题（码/字段/原因/建议/位置）
 * @param capabilities 服务端能力清单（含类型/函数/禁止项/引擎版本）
 * @param previewSql  脱敏的生成 SQL 预览；仅静态校验通过时返回
 * @param l4          L4 结论；静态未通过/未执行时为不可用视图（available=false）
 */
public record FlinkSqlValidateResponse(
        String status,
        List<Stage> stages,
        List<Problem> problems,
        FlinkSqlCapabilitiesView capabilities,
        String previewSql,
        L4View l4) {

    public record Stage(String name, boolean executed, boolean passed, String detail) {
        public static final String STATIC = "static";
        public static final String L4 = "l4";
    }

    public record Problem(String code, String field, String message, String suggestion,
                          Integer position) {
    }

    public record L4View(boolean available, boolean compiled, String detail) {
    }
}
