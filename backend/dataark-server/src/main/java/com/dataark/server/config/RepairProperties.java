package com.dataark.server.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 多余键修复配置（B29）。
 *
 * <p>所有上限都刻意保守：这是**删生产数据**的入口，
 * 宁可让用户分批、多次确认，也不做"一次删几十万行"的便利。
 *
 * @param maxKeys    单次修复最多处理多少个键（默认 1000；超出让用户先用范围/分片缩小核对）
 * @param chunkSize  每批 DELETE 包含多少个键（默认 500，避免单条 SQL 过大）
 */
@ConfigurationProperties(prefix = "dataark.repair")
public record RepairProperties(Integer maxKeys, Integer chunkSize) {

    public int maxKeysOrDefault() {
        return maxKeys == null || maxKeys <= 0 ? 1000 : maxKeys;
    }

    public int chunkSizeOrDefault() {
        return chunkSize == null || chunkSize <= 0 ? 500 : chunkSize;
    }
}
