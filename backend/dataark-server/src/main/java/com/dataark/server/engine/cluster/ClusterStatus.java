package com.dataark.server.engine.cluster;

/**
 * 专属集群实例的状态。
 *
 * <p>刻意把 {@link #LOST} 与 {@link #DESTROYED} 分开：前者是"平台认为它该在、但探测不到"
 * （进程没了/REST 不可达，需要回收残留），后者是"我们主动销毁并已确认干净"。
 * 把两者混成一个"已停止"会让排障时分不清"正常销毁"与"孤儿进程"。
 */
public enum ClusterStatus {
    /** 正在创建（写配置、起 JM/TM、等就绪）。 */
    PROVISIONING,
    /** 已就绪，可提交作业。 */
    RUNNING,
    /** 正在停止/销毁（可能有保存点要等）。 */
    STOPPING,
    /** 已主动销毁且进程/目录已回收。 */
    DESTROYED,
    /** 实例记录在、但探测不到（平台重启后进程丢了，或被人为杀掉）。 */
    LOST,
    /** 创建失败（启动超时/端口占用等），需要人工或巡检回收。 */
    FAILED;

    public boolean terminal() {
        return this == DESTROYED || this == LOST || this == FAILED;
    }

    /** 占用容量（还没释放资源）的状态。 */
    public boolean consumesCapacity() {
        return this == PROVISIONING || this == RUNNING || this == STOPPING;
    }
}
