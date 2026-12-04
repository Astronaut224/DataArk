package com.dataark.server.datasource;

import static org.assertj.core.api.Assertions.assertThat;

import com.dataark.server.datasource.DataSourceCapabilities.CapabilityState;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 数据源能力推导（V0.3.0）。
 *
 * <p>这层最容易造假：把「后端 UP」当成「能 CDC」。用例逐条钉住：
 * 没探测过的能力必须是 NOT_TESTED，前置步骤失败导致的 SKIPPED 也不能算通过。
 */
class DataSourceCapabilitiesTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final DataSourceCapabilities capabilities = new DataSourceCapabilities(mapper);

    private String detail(String... stepPairs) {
        StringBuilder sb = new StringBuilder("{\"steps\":[");
        for (int i = 0; i < stepPairs.length; i += 2) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"name\":\"").append(stepPairs[i])
              .append("\",\"status\":\"").append(stepPairs[i + 1])
              .append("\",\"detail\":\"x\"}");
        }
        return sb.append("]}").toString();
    }

    @Test
    @DisplayName("从未测试：三项都未检测，不把空当成通过")
    void neverTested() {
        var result = capabilities.derive(DataSourceType.DORIS, null, null);
        assertThat(result.jdbc()).isEqualTo(CapabilityState.NOT_TESTED);
        assertThat(result.cdc()).isEqualTo(CapabilityState.NOT_TESTED);
        assertThat(result.streamLoad()).isEqualTo(CapabilityState.NOT_TESTED);
    }

    @Test
    @DisplayName("Doris 全部通过：JDBC 可用、StreamLoad 入口可用，但 CDC 仍是未检测")
    void dorisAllPass() {
        var result = capabilities.derive(
                DataSourceType.DORIS,
                detail("TCP 连通性", "PASS", "JDBC 认证与查询", "PASS", "FE HTTP 端口", "PASS"),
                java.time.Instant.parse("2026-11-30T00:00:00Z"));

        assertThat(result.jdbc()).isEqualTo(CapabilityState.OK);
        assertThat(result.streamLoad()).isEqualTo(CapabilityState.OK);
        // 关键断言：JDBC 通不等于 CDC 通，平台没探测过就必须说未检测
        assertThat(result.cdc()).isEqualTo(CapabilityState.NOT_TESTED);
        assertThat(result.checkedAt()).isEqualTo(java.time.Instant.parse("2026-11-30T00:00:00Z"));
    }

    @Test
    @DisplayName("MySQL 只有 JDBC 维度，不显示 StreamLoad")
    void mysqlHasNoStreamLoad() {
        var result = capabilities.derive(
                DataSourceType.MYSQL,
                detail("TCP 连通性", "PASS", "JDBC 认证与查询", "PASS"),
                null);

        assertThat(result.jdbc()).isEqualTo(CapabilityState.OK);
        assertThat(result.streamLoad()).isEqualTo(CapabilityState.NOT_TESTED);
    }

    @Test
    @DisplayName("JDBC 失败：失败态；后续步骤 SKIPPED 不得算成可用")
    void jdbcFailureAndSkippedStep() {
        var result = capabilities.derive(
                DataSourceType.DORIS,
                detail("TCP 连通性", "PASS", "JDBC 认证与查询", "FAIL", "FE HTTP 端口", "SKIPPED"),
                null);

        assertThat(result.jdbc()).isEqualTo(CapabilityState.FAILED);
        assertThat(result.streamLoad()).isEqualTo(CapabilityState.NOT_TESTED);
    }

    @Test
    @DisplayName("明细损坏时降级为未检测，不让列表页报错")
    void corruptDetailDegrades() {
        var result = capabilities.derive(DataSourceType.MYSQL, "not-json", null);
        assertThat(result.jdbc()).isEqualTo(CapabilityState.NOT_TESTED);
    }

    @Test
    @DisplayName("CDC 能力由两段预检决定：都通过才 OK")
    void cdcOkWhenBothPrechecksPass() {
        var result = capabilities.derive(
                DataSourceType.MYSQL,
                detail("JDBC 认证与查询", "PASS", "CDC 权限预检", "PASS", "binlog 配置预检", "PASS"),
                null);

        assertThat(result.cdc()).isEqualTo(CapabilityState.OK);
    }

    @Test
    @DisplayName("CDC 预检 WARN：连得上但跑不起来，必须判 FAILED（不能画成可用）")
    void cdcFailedWhenPrivilegesWarn() {
        var result = capabilities.derive(
                DataSourceType.MYSQL,
                detail("JDBC 认证与查询", "PASS", "CDC 权限预检", "WARN", "binlog 配置预检", "PASS"),
                null);

        assertThat(result.jdbc()).isEqualTo(CapabilityState.OK);
        assertThat(result.cdc()).isEqualTo(CapabilityState.FAILED);
    }

    @Test
    @DisplayName("旧明细只有 JDBC 步骤：CDC 仍未检测，不能因为 UP 就说能 CDC")
    void cdcStaysNotTestedForLegacyDetail() {
        var result = capabilities.derive(DataSourceType.MYSQL, detail("JDBC 认证与查询", "PASS"), null);

        assertThat(result.cdc()).isEqualTo(CapabilityState.NOT_TESTED);
    }
}
