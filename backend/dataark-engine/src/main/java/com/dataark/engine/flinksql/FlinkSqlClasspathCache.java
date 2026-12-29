package com.dataark.engine.flinksql;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * Flink SQL L4 的类加载器缓存（**按目录组合进程级复用**）。
 *
 * <p>历史实测（tests/etl-l4/LoaderProbe）证明每请求新建 URLClassLoader 会泄漏 Metaspace；
 * 这里沿用同一个原则：同一组 Flink/CDC 目录只创建一个 loader，失败结果也缓存。
 *
 * <p>与 CDC L4 的差别：首期 Flink SQL 只需要 mysql/doris 两个 pipeline connector 与
 * mysql-connector-j，刻意不加载 {@code flink-cdc-dist}，避免与 Flink Planner 的类发生冲突。
 */
final class FlinkSqlClasspathCache {

    record Entry(ClassLoader loader, String unavailableReason) {

        static Entry ok(ClassLoader loader) {
            return new Entry(loader, null);
        }

        static Entry failed(String reason) {
            return new Entry(null, reason);
        }

        boolean available() {
            return loader != null;
        }
    }

    private static final Map<String, Entry> CACHE = new ConcurrentHashMap<>();

    private FlinkSqlClasspathCache() {
    }

    static Entry entry(Path flinkHome, Path cdcHome) {
        return CACHE.computeIfAbsent(cacheKey(flinkHome, cdcHome),
                key -> create(flinkHome, cdcHome));
    }

    static int cachedSize() {
        return CACHE.size();
    }

    static void clearForTests() {
        CACHE.clear();
    }

    static String cacheKey(Path flinkHome, Path cdcHome) {
        return "flinksql|" + normalize(flinkHome) + "|" + normalize(cdcHome);
    }

    private static String normalize(Path path) {
        return path == null ? "-" : path.toAbsolutePath().normalize().toString();
    }

    private static Entry create(Path flinkHome, Path cdcHome) {
        if (flinkHome == null) {
            return Entry.failed("未配置 Flink 目录（DATAARK_ENGINE_FLINK_HOME / FLINK_HOME）");
        }
        if (cdcHome == null) {
            return Entry.failed("未配置 Flink CDC 目录（DATAARK_ENGINE_FLINK_CDC_HOME）");
        }
        try {
            Path flinkLib = flinkHome.resolve("lib");
            Path cdcLib = cdcHome.resolve("lib");
            if (!Files.isDirectory(flinkLib)) {
                return Entry.failed("Flink 目录下没有 lib：" + flinkLib);
            }
            if (!Files.isDirectory(cdcLib)) {
                return Entry.failed("Flink CDC 目录下没有 lib：" + cdcLib);
            }
            List<Path> flinkJars = jars(flinkLib);
            if (flinkJars.isEmpty()) {
                return Entry.failed("Flink lib 下没有 jar：" + flinkLib);
            }
            List<Path> connectorJars = new ArrayList<>();
            boolean mysql = false;
            boolean doris = false;
            boolean driver = false;
            for (Path jar : jars(cdcLib)) {
                String name = jar.getFileName().toString().toLowerCase(Locale.ROOT);
                if (name.startsWith("flink-cdc-pipeline-connector-mysql")) {
                    mysql = true;
                    connectorJars.add(jar);
                } else if (name.startsWith("flink-cdc-pipeline-connector-doris")) {
                    doris = true;
                    connectorJars.add(jar);
                } else if (name.startsWith("mysql-connector-j")) {
                    driver = true;
                    connectorJars.add(jar);
                }
            }
            if (!mysql || !doris) {
                return Entry.failed("Flink CDC lib 缺少 mysql/doris pipeline connector jar：" + cdcLib);
            }
            if (!driver) {
                return Entry.failed("Flink CDC lib 缺少 mysql-connector-j jar：" + cdcLib);
            }
            List<URL> urls = new ArrayList<>();
            for (Path jar : flinkJars) {
                urls.add(jar.toUri().toURL());
            }
            for (Path jar : connectorJars) {
                urls.add(jar.toUri().toURL());
            }
            URLClassLoader loader = new URLClassLoader(urls.toArray(URL[]::new),
                    ClassLoader.getPlatformClassLoader());
            return Entry.ok(loader);
        } catch (IOException | RuntimeException e) {
            return Entry.failed("创建 Flink SQL L4 类加载器失败：" + describe(e));
        }
    }

    private static List<Path> jars(Path dir) throws IOException {
        try (Stream<Path> stream = Files.list(dir)) {
            return stream.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".jar"))
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .toList();
        }
    }

    private static String describe(Throwable throwable) {
        String message = throwable.getMessage();
        if (message == null || message.isBlank()) {
            message = throwable.getClass().getName();
        }
        message = message.replace('\n', ' ').replace('\r', ' ').trim();
        return message.length() > 300 ? message.substring(0, 300) + "…" : message;
    }
}
