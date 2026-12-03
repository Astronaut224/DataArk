package com.dataark.server.datasource;

import com.dataark.server.common.api.ApiResponse;
import com.dataark.server.common.web.TraceIdFilter;
import com.dataark.server.datasource.dto.CreateDataSourceRequest;
import com.dataark.server.datasource.dto.DataSourceView;
import com.dataark.server.datasource.dto.TestConnectionRequest;
import com.dataark.server.datasource.dto.TestStoredConnectionRequest;
import com.dataark.server.datasource.dto.UpdateDataSourceRequest;
import com.dataark.server.datasource.probe.ConnectionTestResult;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * 数据源管理 API。
 *
 * <p>契约见 {@code docs/openapi/dataark-api-v1.yaml}。密码字段只写不读：
 * 任何响应都不会出现 {@code password} / 密文。
 */
@RestController
@RequestMapping("/api/v1/datasources")
public class DataSourceController {

    private final DataSourceService dataSourceService;

    public DataSourceController(DataSourceService dataSourceService) {
        this.dataSourceService = dataSourceService;
    }

    @GetMapping
    public ApiResponse<List<DataSourceView>> list() {
        return ApiResponse.ok(dataSourceService.list(), traceId());
    }

    @GetMapping("/{id}")
    public ApiResponse<DataSourceView> get(@PathVariable String id) {
        return ApiResponse.ok(dataSourceService.get(id), traceId());
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<DataSourceView> create(@Valid @RequestBody CreateDataSourceRequest request) {
        return ApiResponse.ok(dataSourceService.create(request), traceId());
    }

    @PutMapping("/{id}")
    public ApiResponse<DataSourceView> update(
            @PathVariable String id, @Valid @RequestBody UpdateDataSourceRequest request) {
        return ApiResponse.ok(dataSourceService.update(id, request), traceId());
    }

    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(@PathVariable String id) {
        dataSourceService.delete(id);
        return ApiResponse.ok(null, traceId());
    }

    /** 保存前试连：使用请求中的临时凭据，不落库。 */
    @PostMapping("/test")
    public ApiResponse<ConnectionTestResult> testConnection(@Valid @RequestBody TestConnectionRequest request) {
        return ApiResponse.ok(dataSourceService.testInline(request), traceId());
    }

    /** 测试已保存数据源；可临时覆盖密码（不写库），并刷新数据源状态。 */
    @PostMapping("/{id}/test")
    public ApiResponse<ConnectionTestResult> testStored(
            @PathVariable String id, @Valid @RequestBody(required = false) TestStoredConnectionRequest request) {
        return ApiResponse.ok(dataSourceService.testStored(id, request), traceId());
    }

    private static String traceId() {
        return TraceIdFilter.currentTraceId();
    }
}
