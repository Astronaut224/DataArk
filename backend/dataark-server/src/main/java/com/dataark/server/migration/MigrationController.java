package com.dataark.server.migration;

import com.dataark.server.common.api.ApiResponse;
import com.dataark.server.common.web.TraceIdFilter;
import com.dataark.server.migration.dto.MigrationView;
import com.dataark.server.migration.dto.UpdateDraftRequest;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * Kettle 迁移 API（T009）。
 *
 * <p>语义：
 * <ul>
 *   <li>上传后可得到「迁移报告 + TaskSpec 草稿」，**不会**自动创建任务；</li>
 *   <li>平台不执行上传文件里的任何内容（SQL/脚本/命令）；</li>
 *   <li>不安全输入（XXE/Zip Slip/炸弹）返回 400 并说明原因。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1")
public class MigrationController {

    private final MigrationService migrationService;

    public MigrationController(MigrationService migrationService) {
        this.migrationService = migrationService;
    }

    /** 上传 .kjb / .ktr / .zip；zip 内多个文件会返回多条记录。 */
    @PostMapping("/migrations")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<List<MigrationView>> upload(@RequestParam("file") MultipartFile file) {
        return ApiResponse.ok(migrationService.upload(file), traceId());
    }

    @GetMapping("/migrations")
    public ApiResponse<List<MigrationView>> list(@RequestParam(defaultValue = "50") int limit) {
        return ApiResponse.ok(migrationService.list(limit), traceId());
    }

    @GetMapping("/migrations/{id}")
    public ApiResponse<MigrationView> get(@PathVariable String id) {
        return ApiResponse.ok(migrationService.get(id), traceId());
    }

    /**
     * 用人工修正后的表映射重算草稿（V0.3.0 迁移向导闭环）。
     *
     * <p>整体替换 tables，不改原始 report；返回重算后的完整视图，
     * 前端据此刷新映射表与「可自动迁移」标志。
     */
    @PostMapping("/migrations/{id}/draft")
    public ApiResponse<MigrationView> updateDraft(
            @PathVariable String id,
            @Valid @RequestBody UpdateDraftRequest request) {
        return ApiResponse.ok(migrationService.updateDraft(id, request), traceId());
    }

    private String traceId() {
        return TraceIdFilter.currentTraceId();
    }
}
