package com.dataark.server.datasource;

import com.dataark.server.datasource.probe.ProbeStatus;
import com.dataark.server.datasource.probe.ProbeStep;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 数据源「能力状态」推导（V0.3.0）。
 *
 * <p>为什么需要这一层：连接测试返回的是分步结果（TCP → JDBC → FE HTTP），
 * 而界面要回答的是业务问题——「能查吗」「能 CDC 吗」「能 Stream Load 吗」。
 * 二者不是一一对应，必须显式映射，不能拿一句 UP 糊过去：
 *
 * <ul>
 *   <li><b>JDBC 查询</b>：由「JDBC 认证与查询」这一步决定；</li>
 *   <li><b>CDC</b>：由「CDC 权限预检」与「binlog 配置预检」两步决定（2026-12-03 新增真实探测）。
 *       任一步 WARN/FAIL 即视为不可用——缺 {@code REPLICATION CLIENT} 的库连得上但跑不了 CDC，
 *       把它画成可用就是骗人；两步都没跑（旧数据、Doris、或探测失败）时才回到 NOT_TESTED；</li>
 *   <li><b>Stream Load</b>：只有 Doris 有这一项，由「FE HTTP 端口」决定。
 *       注意它只证明 FE HTTP 可达，不等于 BE 写入链路可用，界面上要写明这点。</li>
 * </ul>
 */
public final class DataSourceCapabilities {

    private static final Logger log = LoggerFactory.getLogger(DataSourceCapabilities.class);

    private static final String STEP_JDBC = "JDBC 认证与查询";
    private static final String STEP_HTTP = "FE HTTP 端口";
    private static final String STEP_PRIVILEGES = "CDC 权限预检";
    private static final String STEP_BINLOG = "binlog 配置预检";

    /** 单项能力状态。 */
    public enum CapabilityState {
        /** 最近一次测试通过 */
        OK,
        /** 最近一次测试失败 */
        FAILED,
        /** 平台未做该项探测，或从未测试过 */
        NOT_TESTED
    }

    /**
     * @param jdbc        JDBC 查询能力
     * @param cdc         CDC（binlog）能力：由两段 CDC 预检决定，未跑过则 NOT_TESTED
     * @param streamLoad  Doris Stream Load 入口（FE HTTP）；MySQL 恒为 NOT_TESTED
     * @param checkedAt   最近一次测试时间
     */
    public record Capabilities(
            CapabilityState jdbc,
            CapabilityState cdc,
            CapabilityState streamLoad,
            java.time.Instant checkedAt) {
    }

    private final ObjectMapper mapper;

    public DataSourceCapabilities(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    /** 把落库的 JSON 明细解析成三项能力状态；解析失败按"未检测"处理，不抛给界面。 */
    public Capabilities derive(DataSourceType type, String detailJson, java.time.Instant checkedAt) {
        if (detailJson == null || detailJson.isBlank()) {
            return new Capabilities(CapabilityState.NOT_TESTED, CapabilityState.NOT_TESTED,
                    CapabilityState.NOT_TESTED, checkedAt);
        }
        try {
            JsonNode root = mapper.readTree(detailJson);
            List<ProbeStep> steps = readSteps(root);
            CapabilityState jdbc = stateOf(steps, STEP_JDBC);
            CapabilityState streamLoad = type == DataSourceType.DORIS
                    ? stateOf(steps, STEP_HTTP)
                    : CapabilityState.NOT_TESTED;
            CapabilityState cdc = type == DataSourceType.MYSQL
                    ? cdcState(steps)
                    : CapabilityState.NOT_TESTED;
            return new Capabilities(jdbc, cdc, streamLoad, checkedAt);
        } catch (Exception ex) {
            // 明细坏了不影响列表可用性：降级为"未检测"，并在日志里留痕
            log.warn("数据源探测明细解析失败，按未检测处理 type={}", type, ex);
            return new Capabilities(CapabilityState.NOT_TESTED, CapabilityState.NOT_TESTED,
                    CapabilityState.NOT_TESTED, checkedAt);
        }
    }

    private List<ProbeStep> readSteps(JsonNode root) {
        JsonNode steps = root.path("steps");
        if (!steps.isArray()) {
            return List.of();
        }
        List<ProbeStep> result = new java.util.ArrayList<>();
        for (JsonNode step : steps) {
            ProbeStatus status;
            try {
                status = ProbeStatus.valueOf(step.path("status").asText());
            } catch (IllegalArgumentException ex) {
                status = ProbeStatus.SKIPPED;
            }
            result.add(new ProbeStep(
                    step.path("name").asText(""),
                    status,
                    step.path("detail").asText(""),
                    0L));
        }
        return result;
    }

    /**
     * CDC 能力：两段预检都 PASS 才算可用；任一 WARN/FAIL 即不可用。
     *
     * <p>为什么 WARN 也判 {@code FAILED}：{@code WARN} 的语义是"连得上但跑不起来"
     * （缺 REPLICATION CLIENT、log_bin=OFF 之类），对"能不能 CDC"这个问题的答案就是"不能"。
     * 只有两步都没跑到（旧明细、Doris、探测本身失败）才回到 NOT_TESTED。
     */
    private CapabilityState cdcState(List<ProbeStep> steps) {
        List<ProbeStep> relevant = steps.stream()
                .filter(step -> STEP_PRIVILEGES.equals(step.name()) || STEP_BINLOG.equals(step.name()))
                .toList();
        if (relevant.isEmpty()) {
            return CapabilityState.NOT_TESTED;
        }
        boolean blocked = relevant.stream()
                .anyMatch(step -> step.status() == ProbeStatus.FAIL || step.status() == ProbeStatus.WARN);
        if (blocked) {
            return CapabilityState.FAILED;
        }
        boolean allPass = relevant.stream().allMatch(step -> step.status() == ProbeStatus.PASS);
        return allPass ? CapabilityState.OK : CapabilityState.NOT_TESTED;
    }

    private CapabilityState stateOf(List<ProbeStep> steps, String name) {        for (ProbeStep step : steps) {
            if (!name.equals(step.name())) {
                continue;
            }
            return switch (step.status()) {
                case PASS -> CapabilityState.OK;
                case FAIL -> CapabilityState.FAILED;
                // SKIPPED 表示前置步骤失败，这项根本没测到 —— 不能算失败，也不能算通过
                default -> CapabilityState.NOT_TESTED;
            };
        }
        return CapabilityState.NOT_TESTED;
    }
}
