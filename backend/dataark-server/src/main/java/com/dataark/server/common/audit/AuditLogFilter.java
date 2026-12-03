package com.dataark.server.common.audit;

import com.dataark.server.common.api.ApiException;
import java.time.format.DateTimeParseException;
import java.util.Locale;

/**
 * 审计查询条件（B11）。
 *
 * <p>约定：
 * <ul>
 *   <li>所有文本条件为**精确匹配**（actor / action / objectType / objectId）；
 *       {@code keyword} 才是 {@code detail} 的子串模糊匹配；</li>
 *   <li>时间范围 {@code [from, to]} 两端都是**闭区间**，输入为 ISO-8601 时刻，
 *       统一转成 {@link AuditTimestamps} 的固定宽度形式后再比较；</li>
 *   <li>空串视为「不筛选」——前端清空输入框后不必区分空串与缺省。</li>
 * </ul>
 *
 * <p>非法输入一律 400，而不是静默忽略：审计查询「悄悄少给/多给数据」比报错更危险。
 *
 * @param actor      操作者（精确）
 * @param action     动作（精确）
 * @param objectType 对象类型（精确）
 * @param objectId   对象 id（精确）
 * @param result     SUCCESS / FAILED
 * @param from       起始时刻（含），固定宽度形式
 * @param to         结束时刻（含），固定宽度形式
 * @param keyword    detail 子串（已转义 LIKE 通配符）
 * @param page       页码，从 1 开始
 * @param size       每页条数
 */
public record AuditLogFilter(
        String actor,
        String action,
        String objectType,
        String objectId,
        String result,
        String from,
        String to,
        String keyword,
        int page,
        int size) {

    /** 每页上限：防止一次拉全表把库/浏览器拖死。 */
    public static final int MAX_SIZE = 200;
    public static final int DEFAULT_SIZE = 50;
    /** 子串关键字最大长度：LIKE '%x%' 太长既无意义又慢。 */
    public static final int MAX_KEYWORD = 100;

    public static AuditLogFilter of(String actor, String action, String objectType, String objectId,
                                    String result, String from, String to, String keyword,
                                    Integer page, Integer size) {
        String normalizedResult = blankToNull(result);
        if (normalizedResult != null) {
            normalizedResult = normalizedResult.toUpperCase(Locale.ROOT);
            if (!AuditLogRepository.SUCCESS.equals(normalizedResult)
                    && !AuditLogRepository.FAILED.equals(normalizedResult)) {
                throw ApiException.badRequest("result 只支持 SUCCESS / FAILED");
            }
        }

        String normalizedFrom = canonicalOrNull(from, "from");
        String normalizedTo = canonicalOrNull(to, "to");
        if (normalizedFrom != null && normalizedTo != null && normalizedFrom.compareTo(normalizedTo) > 0) {
            throw ApiException.badRequest("from 不能晚于 to");
        }

        String normalizedKeyword = blankToNull(keyword);
        if (normalizedKeyword != null && normalizedKeyword.length() > MAX_KEYWORD) {
            throw ApiException.badRequest("keyword 最长 " + MAX_KEYWORD + " 个字符");
        }

        int effectivePage = page == null ? 1 : page;
        if (effectivePage < 1) {
            throw ApiException.badRequest("page 从 1 开始");
        }
        int effectiveSize = size == null ? DEFAULT_SIZE : size;
        if (effectiveSize < 1 || effectiveSize > MAX_SIZE) {
            throw ApiException.badRequest("size 取值范围 1-" + MAX_SIZE);
        }

        return new AuditLogFilter(
                blankToNull(actor), blankToNull(action), blankToNull(objectType), blankToNull(objectId),
                normalizedResult, normalizedFrom, normalizedTo, normalizedKeyword,
                effectivePage, effectiveSize);
    }

    /** 跳过的行数（供 SQL LIMIT/OFFSET）。 */
    public int offset() {
        return (page - 1) * size;
    }

    private static String canonicalOrNull(String value, String field) {
        String trimmed = blankToNull(value);
        if (trimmed == null) {
            return null;
        }
        try {
            return AuditTimestamps.canonical(trimmed);
        } catch (DateTimeParseException e) {
            // 把输入回显进错误信息，但输入可能是任意用户文本；这里只回显字段名与格式要求
            throw ApiException.badRequest(
                    field + " 需要 ISO-8601 时刻，例如 2026-11-24T00:00:00Z");
        }
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
