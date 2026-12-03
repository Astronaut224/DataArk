package com.dataark.server.task.dto;

import java.util.List;

/**
 * 试校验结果：不落库、不提交，只回答「这份配置能不能变成合法 pipeline」。
 *
 * @param valid       是否通过
 * @param problems    问题列表（为空表示通过）；一次返回全部问题
 * @param yamlPreview 脱敏 YAML；valid=false 时可能为 null
 */
/**
 * 试校验结果。
 *
 * @param problems 阻断保存的问题（非空即 valid=false）
 * @param warnings 不阻断、但用户必须知道的风险（如「同表另一个任务写了重叠的列」）
 */
public record TaskValidationResult(
        boolean valid,
        List<String> problems,
        String yamlPreview,
        List<String> warnings) {
}
