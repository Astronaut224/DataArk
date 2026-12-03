package com.dataark.server.query;

import com.dataark.server.common.api.ApiResponse;
import com.dataark.server.common.web.TraceIdFilter;
import com.dataark.server.query.dto.QueryResult;
import com.dataark.server.query.dto.RunQueryRequest;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 数据源只读查询 API（ADR-0042）。
 *
 * <p>权限：所有登录用户可读（只读查询的风险是"看数据"，不是"改数据"）；
 * 写操作在本接口上**不存在**，因此不需要额外的角色细分。
 *
 * <p>两个接口的分工：
 * <ul>
 *   <li>{@code GET …/tables/{table}/rows}：分页浏览表数据，SQL 由服务端拼（表名/排序列/方向都过白名单）；</li>
 *   <li>{@code POST …/query}：执行用户手写的只读 SQL，由 {@code SqlReadOnlyGuard} 把关。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/datasources")
public class QueryController {

    private final QueryExecutionService queryService;

    public QueryController(QueryExecutionService queryService) {
        this.queryService = queryService;
    }

    /**
     * 表数据分页浏览。
     *
     * @param orderBy 排序列（目标列名）；为空时用主键，无主键则提示顺序不稳定
     * @param order   {@code ASC} / {@code DESC}
     */
    @GetMapping("/{id}/tables/{table}/rows")
    public ApiResponse<QueryResult> rows(@PathVariable String id,
                                         @PathVariable String table,
                                         @RequestParam(name = "limit", required = false) Integer limit,
                                         @RequestParam(name = "offset", required = false) Integer offset,
                                         @RequestParam(name = "orderBy", required = false) String orderBy,
                                         @RequestParam(name = "order", required = false) String order) {
        return ApiResponse.ok(queryService.rows(id, table, limit, offset, orderBy, order), traceId());
    }

    /** 执行只读 SQL。 */
    @PostMapping("/{id}/query")
    public ApiResponse<QueryResult> query(@PathVariable String id,
                                          @Valid @RequestBody RunQueryRequest request) {
        return ApiResponse.ok(queryService.run(id, request), traceId());
    }

    private static String traceId() {
        return TraceIdFilter.currentTraceId();
    }
}
