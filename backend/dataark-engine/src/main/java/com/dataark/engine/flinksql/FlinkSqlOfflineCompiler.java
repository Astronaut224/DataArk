package com.dataark.engine.flinksql;

import java.util.List;

/**
 * Flink SQL L4 离线编译门面。
 *
 * <p>实现必须**不提交作业、不连接源库/目标库**；这里接收平台渲染好的语句列表，
 * 逐条在 Flink Planner 中注册 DDL 并 explain INSERT。
 */
@FunctionalInterface
public interface FlinkSqlOfflineCompiler {

    FlinkSqlCompileResult compile(List<String> statements);

    static FlinkSqlOfflineCompiler unavailable(String reason) {
        return statements -> FlinkSqlCompileResult.unavailable(reason);
    }
}
