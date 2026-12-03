package com.dataark.server.backfill;

/** 分片状态。 */
public enum ShardStatus {
    PENDING,
    RUNNING,
    SUCCEEDED,
    FAILED,
    /** 作业被取消，未执行的分片标记为 SKIPPED。 */
    SKIPPED
}
