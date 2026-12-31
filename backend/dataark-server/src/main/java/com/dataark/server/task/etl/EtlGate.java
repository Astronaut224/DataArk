package com.dataark.server.task.etl;

import com.dataark.server.feature.FeatureKey;
import com.dataark.server.feature.FeatureSwitchService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * ETL 功能闸门：**服务端**统一判断是否允许使用 ETL 能力。
 *
 * <p>为什么要单独一个组件：前端隐藏入口只是体验，**安全边界必须在服务端**
 * （你的要求：不能仅依赖前端隐藏）。所有 ETL 相关入口（保存、试算、提交）都必须先过这里。
 */
@Component
public class EtlGate {

    private final FeatureSwitchService featureSwitchService;
    private final EtlProperties properties;

    public EtlGate(FeatureSwitchService featureSwitchService, EtlProperties properties) {
        this.featureSwitchService = featureSwitchService;
        this.properties = properties;
    }

    /** 是否启用（读运行时开关；供界面/健康检查读取，不抛异常）。 */
    public boolean enabled() {
        return featureSwitchService.enabled(FeatureKey.ETL);
    }

    /** 是否要求 L4 校验。 */
    public boolean l4Required() {
        return properties.l4Required();
    }

    /**
     * 断言 ETL 已启用；未启用时抛 403。
     *
     * <p>错误文案指向运维中心「功能开关」，避免用户以为只能改配置文件重启。
     */
    public void requireEnabled() {
        if (!enabled()) {
            throw new EtlDisabledException();
        }
    }

    /** 开关关闭时的业务异常（映射为 403 + {@code ETL_DISABLED}）。 */
    public static class EtlDisabledException extends RuntimeException {

        public EtlDisabledException() {
            super("ETL 能力当前未启用，请联系管理员在「运维中心 → 功能开关」开启后重试");
        }

        public HttpStatus status() {
            return HttpStatus.FORBIDDEN;
        }
    }
}
