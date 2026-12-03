package com.dataark.server.health;

import java.time.Duration;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

/**
 * 健康信息采集：只采集进程自述信息，不访问任何数据库或外部系统。
 *
 * <p>这样 T001 的健康检查可以在完全离线的开发机上运行，也不会因生产库状态影响启动判定。
 */
@Service
public class HealthService {

    private final String application;
    private final String version;
    private final String profile;
    private final Instant startedAt;

    public HealthService(
            Environment environment,
            @Value("${dataark.app.name:dataark-server}") String application,
            @Value("${dataark.app.version:unknown}") String version) {
        this.application = application;
        this.version = version;
        this.profile = resolveProfile(environment);
        this.startedAt = Instant.now();
    }

    public HealthStatus current() {
        Instant now = Instant.now();
        return new HealthStatus(
                "UP",
                application,
                version,
                profile,
                System.getProperty("java.version"),
                startedAt,
                Math.max(0L, Duration.between(startedAt, now).toSeconds()));
    }

    private static String resolveProfile(Environment environment) {
        String[] activeProfiles = environment.getActiveProfiles();
        return activeProfiles.length == 0 ? "default" : String.join(",", activeProfiles);
    }
}
