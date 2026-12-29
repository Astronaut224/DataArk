package com.dataark.server.task.flinksql.dto;

import com.dataark.engine.flinksql.FlinkSqlCapabilities;
import java.util.List;

/** 服务端能力清单（前端只消费，不重复维护）。 */
public record FlinkSqlCapabilitiesView(
        String phase,
        List<String> types,
        List<String> functions,
        List<String> operators,
        List<String> projections,
        List<String> forbidden,
        Limits limits,
        EngineVersions engine,
        boolean expressionsSupported,
        boolean whereSupported) {

    public record Limits(int maxSqlLength, int tableCount, int parallelism, int projectionItems) {
    }

    public record EngineVersions(String flink, String flinkCdc, String dorisConnector) {
    }

    public static FlinkSqlCapabilitiesView from(FlinkSqlCapabilities capabilities) {
        return new FlinkSqlCapabilitiesView(
                capabilities.phase(),
                capabilities.types(),
                capabilities.functions(),
                capabilities.operators(),
                capabilities.projections(),
                capabilities.forbidden(),
                new Limits(capabilities.limits().maxSqlLength(),
                        capabilities.limits().tableCount(),
                        capabilities.limits().parallelism(),
                        capabilities.limits().projectionItems()),
                new EngineVersions(capabilities.engine().flink(),
                        capabilities.engine().flinkCdc(),
                        capabilities.engine().dorisConnector()),
                capabilities.expressionsSupported(),
                capabilities.whereSupported());
    }
}
