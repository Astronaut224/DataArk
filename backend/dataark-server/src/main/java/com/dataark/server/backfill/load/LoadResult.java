package com.dataark.server.backfill.load;

/**
 * Doris Stream Load 结果。
 *
 * @param loadedRows Doris 实际入库行数
 * @param alreadyLoaded 是否因为 label 已存在而跳过（幂等写入，视为成功）
 * @param rawStatus Doris 返回的 Status 字段（Success / Publish Timeout / Fail / Label Already Exists）
 */
public record LoadResult(long loadedRows, boolean alreadyLoaded, String rawStatus) {

    /** Success 与 Publish Timeout（已入库、暂不可见）都算成功；Label 已存在算幂等成功。 */
    public boolean success() {
        return alreadyLoaded
                || "Success".equalsIgnoreCase(rawStatus)
                || "Publish Timeout".equalsIgnoreCase(rawStatus);
    }
}
