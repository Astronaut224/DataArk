package com.dataark.server.task.etl;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * ETL 功能开关（`dataark.etl.*`）。
 *
 * <p>**默认全部关闭**：这不是"待办开关"，而是生产隔离手段（ETL-P2-DESIGN §7）。
 * 关闭时：接口返回 403、不读源/目标元数据、不加载 CDC jar、不生成 transform，
 * 代码路径与 P2 之前完全一致。
 *
 * @param enabled 总开关。{@code false}（默认）时 ETL 能力整体不可用
 * @param l4Mode  L4 策略：{@code required}（默认）——L4 不可用即拒绝保存；
 *                {@code off}——仅限开发环境，界面必须显示"未通过真实引擎校验"
 */
@ConfigurationProperties(prefix = "dataark.etl")
public record EtlProperties(Boolean enabled, String l4Mode) {

    /** L4 策略取值。 */
    public static final String L4_REQUIRED = "required";
    public static final String L4_OFF = "off";

    /** 是否启用 ETL 能力（默认关闭）。 */
    public boolean etlEnabled() {
        return enabled != null && enabled;
    }

    /** 是否要求 L4（默认要求）。 */
    public boolean l4Required() {
        if (l4Mode == null || l4Mode.isBlank()) {
            return true;
        }
        return !L4_OFF.equalsIgnoreCase(l4Mode.trim());
    }
}
