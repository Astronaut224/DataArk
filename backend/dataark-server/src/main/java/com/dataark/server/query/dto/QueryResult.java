package com.dataark.server.query.dto;

import java.util.List;

/**
 * 一次只读查询的结果。
 *
 * @param columns   列定义（名称 + 类型原文）
 * @param rows      行数据；单元格类型见 ADR-0042 §5：
 *                  {@code null}=SQL NULL、字符串=文本/大数/时间、数字=安全范围内的整数或浮点
 * @param rowCount  实际返回行数（= {@code rows.size()}，单独给出便于前端直接展示）
 * @param truncated 是否被行数/字节上限截断。**必须如实标注**：
 *                  少给了数据却不说，用户会以为结果就是全部
 * @param elapsedMs 服务端耗时（毫秒）
 * @param warnings  非致命提示（单元格被截断、结果被截断等）
 */
public record QueryResult(
        List<QueryColumn> columns,
        List<List<Object>> rows,
        int rowCount,
        boolean truncated,
        long elapsedMs,
        List<String> warnings) {
}
