package com.dataark.server.switchover;

/**
 * 配置升级切换的状态机（B04）。
 *
 * <p>目标只有一个：**升级期间该表不停同步**。所以顺序是「先起新 → 等稳定 → 再停旧」，
 * 而且任何失败都要回到「旧作业还在跑」这个安全侧——旧作业是当前唯一在跑的东西，
 * 停了它又没起新的，就是数据静默断流。
 *
 * <pre>
 * PENDING ──confirm──▶ STARTING_NEW ──新作业 RUNNING──▶ RUNNING_BOTH
 *                            │                              │ settle 到点
 *                            │ 新作业失败/取消                ▼
 *                            └──────────────▶ ABORTED   DRAINING_OLD
 *                                               （旧作业继续跑）  │ 旧作业终态
 *                                                                ▼
 *                                                            SUCCEEDED
 *                            DRAINING_OLD 超时未停净 ──▶ FAILED（两个都在跑，必须人工）
 * </pre>
 *
 * <p>注意 {@link #DRAINING_OLD} 开始后**不允许取消**：此时旧作业已经在停，
 * 取消会把两个作业都停掉，直接造成断流。
 */
public enum SwitchoverStatus {
    /** 已创建，等待人工确认（确认前不产生任何副作用）。 */
    PENDING,
    /** 已确认：正在启动新版本（可能排队等资源）。旧作业仍在跑。 */
    STARTING_NEW,
    /** 新作业已 RUNNING，与旧作业并存；等待 settle 窗口结束。 */
    RUNNING_BOTH,
    /** 已请求优雅停止旧作业（触发保存点），等待其收敛。 */
    DRAINING_OLD,
    /** 旧作业已停，新作业接管。终态。 */
    SUCCEEDED,
    /** 切换中止：新作业没起来/被取消，**旧作业继续运行**（没有断流）。终态。 */
    ABORTED,
    /** 旧作业停不下来：两个作业同时写同一张表，必须人工处理。终态。 */
    FAILED;

    public boolean terminal() {
        return this == SUCCEEDED || this == ABORTED || this == FAILED;
    }

    public boolean active() {
        return !terminal();
    }

    /** 旧作业是否已经开始停（此后取消会同时停掉两个作业，因此拒绝取消）。 */
    public boolean oldStopping() {
        return this == DRAINING_OLD;
    }
}
