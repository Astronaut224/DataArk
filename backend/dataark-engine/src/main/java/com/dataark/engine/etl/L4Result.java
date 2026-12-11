package com.dataark.engine.etl;

/**
 * L4 校验结果。
 *
 * <p>**三态而不是布尔**：{@code available=false} 表示"本机没有 CDC 依赖，无法校验"，
 * 这**不等于通过**——调用方必须把这种情况显式呈现给用户（{@code E200}），
 * 不能因为"没报错"就认为表达式可执行。这是 P0 实测反例（MySQL 能算、CDC 运行期崩）的直接产物。
 *
 * @param available 是否真的执行了校验（依赖可用）
 * @param compiled  校验是否通过（{@code available=false} 时为 {@code false}）
 * @param detail    失败原因摘要（已截断，不含敏感信息）
 */
public record L4Result(boolean available, boolean compiled, String detail) {

    public static L4Result passed() {
        return new L4Result(true, true, "");
    }

    public static L4Result rejected(String detail) {
        return new L4Result(true, false, detail);
    }

    public static L4Result unavailable(String detail) {
        return new L4Result(false, false, detail);
    }

    /** 是否可以作为"已通过 L4"对外表述。 */
    public boolean verifiedOk() {
        return available && compiled;
    }
}
