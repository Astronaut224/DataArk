package com.dataark.server;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 载数方舟（DataArk）管理 API 启动类。
 *
 * <p>T001 职责边界：仅提供最小可运行的管理端骨架（健康检查 + 统一响应 + 链路追踪号）。
 * 数据源、任务、CDC、补数、核对、Kettle 迁移能力属于后续里程碑，不在本类或其子包中提前实现。
 */
@SpringBootApplication
@EnableScheduling
public class DataArkServerApplication {

    public static void main(String[] args) {
        SpringApplication.run(DataArkServerApplication.class, args);
    }
}
