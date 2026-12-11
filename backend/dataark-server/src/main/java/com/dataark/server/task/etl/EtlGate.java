package com.dataark.server.task.etl;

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

    private final EtlProperties properties;

    public EtlGate(EtlProperties properties) {
        this.properties = properties;
    }

    /** 是否启用（供界面/健康检查读取，不抛异常）。 */
    public boolean enabled() {
        return properties.etlEnabled();
    }

    /** 是否要求 L4 校验。 */
    public boolean l4Required() {
        return properties.l4Required();
    }

    /**
     * 断言 ETL 已启用；未启用时抛 403。
     *
     * <p>错误文案要说明"这是部署开关"，避免用户以为是自己配置错了。
     */
    public void requireEnabled() {
        if (!enabled()) {
            throw new EtlDisabledException();
        }
    }

    /** 开关关闭时的业务异常（映射为 403 + {@code ETL_DISABLED}）。 */
    public static class EtlDisabledException extends RuntimeException {

        public EtlDisabledException() {
            super("本环境未启用 ETL 能力（dataark.etl.enabled=false），请联系管理员在服务端开启");
        }

        public HttpStatus status() {
            return HttpStatus.FORBIDDEN;
        }
    }
}
