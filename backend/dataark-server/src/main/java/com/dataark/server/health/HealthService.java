package com.dataark.server.health;

import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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

    private static final Logger LOG = LoggerFactory.getLogger(HealthService.class);

    private final String application;
    private final String version;
    private final String commit;
    private final String buildTime;
    private final String profile;
    private final Instant startedAt;

    public HealthService(
            Environment environment,
            @Value("${dataark.app.name:dataark-server}") String application,
            @Value("${dataark.app.version:unknown}") String version,
            @Value("${dataark.app.commit:unknown}") String commit,
            @Value("${dataark.app.build-time:unknown}") String buildTime) {
        this.application = application;
        this.version = version;
        this.commit = commit;
        this.buildTime = buildTime;
        this.profile = resolveProfile(environment);
        this.startedAt = Instant.now();
        // 构建标识只打一次：现场排障第一件事是"这台机器跑的是哪个包、哪个提交"，
        // 不必等人去点健康接口或翻 MANIFEST.txt。
        LOG.info("构建标识：application={} version={} commit={} buildTime={}",
                application, version, commit, buildTime);
    }

    public HealthStatus current() {
        Instant now = Instant.now();
        return new HealthStatus(
                "UP",
                application,
                version,
                commit,
                buildTime,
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
