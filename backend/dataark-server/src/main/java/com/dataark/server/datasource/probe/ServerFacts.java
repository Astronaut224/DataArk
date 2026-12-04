package com.dataark.server.datasource.probe;

import java.util.Map;

/**
 * 一次 JDBC 探测顺带取回的源库事实（只读查询，不写库、不改配置）。
 *
 * <p>集中成一个对象而不是散在多个接口里：预检要用它做纯函数判定，
 * 单测就不必真的连库（构造 {@link ServerFacts} 即可）。
 *
 * @param currentUser    {@code SELECT CURRENT_USER()} 的结果，如 {@code reader@10.0.%}；取不到为 null
 * @param grants         {@code SHOW GRANTS} 的原始行；空列表表示没读到
 * @param variables      binlog 相关系统变量（变量名小写 → 值）
 * @param capabilities   实测能力结论：键为 {@code MASTER_STATUS} / {@code BINLOG_EVENTS}
 * @param capabilityNotes 实测能力的说明（被拒原因等，已脱敏）
 */
public record ServerFacts(
        String currentUser,
        java.util.List<String> grants,
        Map<String, String> variables,
        Map<String, CapabilityProbe> capabilities,
        Map<String, String> capabilityNotes) {

    public static final String MASTER_STATUS = "MASTER_STATUS";
    public static final String BINLOG_EVENTS = "BINLOG_EVENTS";

    public ServerFacts {
        grants = grants == null ? java.util.List.of() : java.util.List.copyOf(grants);
        variables = variables == null ? Map.of() : Map.copyOf(variables);
        capabilities = capabilities == null ? Map.of() : Map.copyOf(capabilities);
        capabilityNotes = capabilityNotes == null ? Map.of() : Map.copyOf(capabilityNotes);
    }

    public static ServerFacts empty() {
        return new ServerFacts(null, java.util.List.of(), Map.of(), Map.of(), Map.of());
    }

    /** 是否读到了可用于判定的信息（读不到时预检必须如实说「无法判定」，不能默认通过）。 */
    public boolean hasData() {
        return !grants.isEmpty() || !variables.isEmpty() || !capabilities.isEmpty();
    }

    public CapabilityProbe capability(String name) {
        return capabilities.getOrDefault(name, CapabilityProbe.UNKNOWN);
    }

    public String variable(String name) {
        return variables.get(name);
    }
}
