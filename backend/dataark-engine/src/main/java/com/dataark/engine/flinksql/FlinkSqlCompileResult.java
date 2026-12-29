package com.dataark.engine.flinksql;

/**
 * Flink SQL L4 离线编译结果（三态，与 CDC L4 的 available/compiled 语义一致）。
 */
public record FlinkSqlCompileResult(boolean available, boolean compiled, String detail) {

    public static FlinkSqlCompileResult passed() {
        return new FlinkSqlCompileResult(true, true, "");
    }

    public static FlinkSqlCompileResult rejected(String detail) {
        return new FlinkSqlCompileResult(true, false, detail);
    }

    public static FlinkSqlCompileResult unavailable(String detail) {
        return new FlinkSqlCompileResult(false, false, detail);
    }
}
