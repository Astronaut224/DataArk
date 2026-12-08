package com.dataark.server.recovery;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * 启动时收敛「上次进程遗留的恢复会话」（ADR-0057 / B69 A2）。
 *
 * <p>为什么必须做：执行线程活在进程里。平台重启后，库里那条 {@code RUNNING} 的会话既没有线程在跑，
 * 又会让"同一时刻只允许一个未结束会话"的约束把新会话挡在门外——不收敛的话，人就卡住了。
 * 收成 {@code INTERRUPTED} 后可以再次 start 继续（明细里的 PENDING 还在）。
 */
@Component
public class RecoveryStartup implements ApplicationRunner {

    private final RecoveryService recoveryService;

    public RecoveryStartup(RecoveryService recoveryService) {
        this.recoveryService = recoveryService;
    }

    @Override
    public void run(ApplicationArguments args) {
        recoveryService.markInterruptedOnStartup();
    }
}
