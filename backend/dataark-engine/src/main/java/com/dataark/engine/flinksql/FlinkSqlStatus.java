package com.dataark.engine.flinksql;

/** 四态校验结论；不允许把未验证折叠成通过。 */
public enum FlinkSqlStatus {
    PASSED,
    FAILED,
    L4_UNAVAILABLE,
    UNVERIFIED
}
