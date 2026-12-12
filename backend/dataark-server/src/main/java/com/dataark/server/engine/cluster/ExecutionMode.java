package com.dataark.server.engine.cluster;

/**
 * 任务执行模式（ADR-0062「混合部署」）。
 *
 * <p>为什么需要它：S1 实测每提交一次作业，共享 JobManager 会残留 6 个用户代码类加载器、
 * 约 +13 MiB 且 Full GC 回收不掉（见 S1-METASPACE-ANALYSIS）。**共享集群**（历史默认）
 * 靠容量护栏把"不可控 OOM"换成"可控拒绝"；**专属集群**把每个作业放进自己的 JM+TM 进程，
 * 销毁即归零，残留不跨作业累积。两者并存才是推荐形态，不做全量迁移。
 *
 * <p>默认 {@link #SHARED}：旧任务/旧客户端不传该字段时行为完全不变（迁移风险为零）。
 */
public enum ExecutionMode {

    /** 共享 Flink Session 集群（现有行为）。 */
    SHARED,

    /** 每作业专属 JM+TM 集群：作业停止/取消后进程退出、目录回收。 */
    DEDICATED;

    /** 宽松解析：未知/空值一律按 SHARED（宁可沿用旧行为，也不猜一个新形态）。 */
    public static ExecutionMode of(String raw) {
        if (raw == null || raw.isBlank()) {
            return SHARED;
        }
        String normalized = raw.trim().toUpperCase(java.util.Locale.ROOT);
        if (normalized.equals("SHARED") || normalized.equals("SESSION")) {
            return SHARED;
        }
        if (normalized.equals("DEDICATED") || normalized.equals("PER_JOB")
                || normalized.equals("PER-JOB")) {
            return DEDICATED;
        }
        throw new IllegalArgumentException("未知执行模式：" + raw + "（可选 SHARED / DEDICATED）");
    }

    public boolean dedicated() {
        return this == DEDICATED;
    }
}
