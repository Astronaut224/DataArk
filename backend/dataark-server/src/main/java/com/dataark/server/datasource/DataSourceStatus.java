package com.dataark.server.datasource;

/**
 * 数据源最近一次连接测试结果。
 *
 * <p>{@code UNKNOWN} 表示从未测试过，不能当作“可用”。
 */
public enum DataSourceStatus {
    UNKNOWN,
    UP,
    DOWN
}
