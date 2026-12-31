package com.dataark.server.feature;

import com.dataark.server.auth.SessionStore;
import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.api.ApiResponse;
import com.dataark.server.common.api.ErrorCodes;
import com.dataark.server.common.web.TraceIdFilter;
import com.dataark.server.feature.dto.FeatureSwitchView;
import com.dataark.server.feature.dto.UpdateFeatureSwitchRequest;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 运行时功能开关 API（运维中心 → 功能开关，ADR-0066）。
 *
 * <p>读：所有登录用户可见（透明比隐藏更利于排障）；写：**仅 ADMIN**
 * ——打开一个功能等于对所有人开放新的执行通道，权限与用户管理同级。
 */
@RestController
@RequestMapping("/api/v1/features")
public class FeatureSwitchController {

    private final FeatureSwitchService featureSwitchService;

    public FeatureSwitchController(FeatureSwitchService featureSwitchService) {
        this.featureSwitchService = featureSwitchService;
    }

    /** 全部功能开关的当前状态、默认值与最近修改人。 */
    @GetMapping
    public ApiResponse<List<FeatureSwitchView>> list() {
        return ApiResponse.ok(featureSwitchService.view(), traceId());
    }

    /** 修改单个功能开关；与配置默认值相同则删除覆盖（恢复跟随配置文件）。 */
    @PutMapping("/{key}")
    public ApiResponse<FeatureSwitchView> update(
            @RequestAttribute(name = SessionStore.REQUEST_ATTRIBUTE) SessionStore.Session session,
            @PathVariable String key,
            @Valid @RequestBody UpdateFeatureSwitchRequest request) {
        if (!session.role().canManageFeatures()) {
            throw ApiException.forbidden("只有 ADMIN 可以修改功能开关");
        }
        FeatureKey feature = FeatureKey.fromKey(key)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, ErrorCodes.FEATURE_NOT_FOUND,
                        "未知功能开关：" + key));
        FeatureSwitchView view = featureSwitchService.update(feature, request.enabled(), session.username());
        return ApiResponse.ok(view, traceId());
    }

    private String traceId() {
        return TraceIdFilter.currentTraceId();
    }
}
