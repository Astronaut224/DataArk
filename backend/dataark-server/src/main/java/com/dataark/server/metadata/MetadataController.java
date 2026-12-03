package com.dataark.server.metadata;

import com.dataark.server.common.api.ApiResponse;
import com.dataark.server.common.web.TraceIdFilter;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 数据源元数据只读接口。
 *
 * <p>契约见 {@code docs/openapi/dataark-api-v1.yaml}。所有接口只读，不建表、不改表、不写数据。
 */
@RestController
@RequestMapping("/api/v1/datasources")
public class MetadataController {

    private final MetadataService metadataService;

    public MetadataController(MetadataService metadataService) {
        this.metadataService = metadataService;
    }

    /** 表列表（默认库，来自数据源配置）。 */
    @GetMapping("/{id}/tables")
    public ApiResponse<List<TableInfo>> listTables(@PathVariable String id) {
        return ApiResponse.ok(metadataService.listTables(id), traceId());
    }

    /** 指定表的结构：列、索引（MySQL）或 Key 模型（Doris）。 */
    @GetMapping("/{id}/schema")
    public ApiResponse<TableSchema> schema(@PathVariable String id, @RequestParam("table") String table) {
        return ApiResponse.ok(metadataService.readTable(id, table), traceId());
    }

    private static String traceId() {
        return TraceIdFilter.currentTraceId();
    }
}
