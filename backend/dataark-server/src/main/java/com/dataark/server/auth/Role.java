package com.dataark.server.auth;

/**
 * 角色（B12）。
 *
 * <p>当前只做**认证**与最小授权：写操作要求 ADMIN/OPERATOR，读操作三者皆可。
 * 更细的权限矩阵（按任务/数据源授权）不在本轮范围，登记 DEVELOPMENT-PROGRESS.md 附录 A。
 */
public enum Role {
    /** 全部权限。 */
    ADMIN,
    /** 可建任务、跑补数/核对，不能管理用户。 */
    OPERATOR,
    /** 只读。 */
    VIEWER;

    /** 是否允许执行写操作（创建/修改/删除/启停）。 */
    public boolean canWrite() {
        return this == ADMIN || this == OPERATOR;
    }

    /** 是否允许管理用户。 */
    public boolean canManageUsers() {
        return this == ADMIN;
    }

    /**
     * 是否允许修改**引擎准入策略**（slot 上限、排队参数、单任务并行度上限）。
     *
     * <p>为什么不给 OPERATOR：这些值改大等于放开集群资源闸门，
     * 一个人的调整会影响所有人的提交；与用户管理同级、仅 ADMIN。
     */
    public boolean canManageEngine() {
        return this == ADMIN;
    }

    /**
     * 是否允许修改**运行时功能开关**（运维中心 → 功能开关）。
     *
     * <p>打开一个功能等于对所有人开放新的执行通道（例如 Flink SQL 流式任务），
     * 与用户管理、引擎准入同级，仅 ADMIN。
     */
    public boolean canManageFeatures() {
        return this == ADMIN;
    }
}
