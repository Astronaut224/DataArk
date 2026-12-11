package com.dataark.engine.etl;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * CDC 依赖的类加载器缓存（**按目录复用**，绝不按调用新建）。
 *
 * <p>为什么必须有这层：2026-12-10 实测（`tests/etl-l4/LoaderProbe`）——
 * 每次校验都新建一个 {@link CdcClasspathL4Validator}（进而新建一个 {@code URLClassLoader}）时，
 * 25 轮后 Metaspace 从 0.6 MB 涨到 **477.7 MB**、已加载类从 884 涨到 **78,659**，
 * 且 {@code unloadedClasses=0}（`System.gc()` 也回收不掉：CDC/Janino 的静态缓存攥着 loader）。
 * 复用同一个 loader 时 25 轮**完全持平**。
 *
 * <p>所以：<b>一个进程内，同一组目录只允许存在一个类加载器</b>。
 * 缓存以「CDC 目录 + Flink 目录」的绝对规范路径为键；加载失败的结果同样缓存（避免每次重试都扫目录、打日志）。
 *
 * <p>注意：这里**不关闭** loader。关闭会让已加载的类失效，且 CDC 没有提供卸载钩子；
 * 单个常驻 loader 的占用是固定的（实测约 19 MB 量级），进程退出时随 JVM 释放。
 */
final class CdcClassLoaderCache {

    /** 一个目录组合的加载结果：要么有 loader，要么有不可用原因。 */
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

    private CdcClassLoaderCache() {
    }

    /**
     * 取（或首次创建）该目录组合的类加载器。
     *
     * @param cdcHome   CDC 发行目录（含 {@code lib/*.jar}）
     * @param flinkHome Flink 目录（含 {@code lib/*.jar}）；可为 {@code null}
     */
    static Entry entry(Path cdcHome, Path flinkHome) {
        return CACHE.computeIfAbsent(cacheKey(cdcHome, flinkHome), key -> create(cdcHome, flinkHome));
    }

    /** 供测试断言"同一组目录只建一个 loader"。 */
    static int cachedSize() {
        return CACHE.size();
    }

    /** 仅测试使用：清空缓存（生产不应调用，否则会重新制造多个 loader）。 */
    static void clearForTests() {
        CACHE.clear();
    }

    static String cacheKey(Path cdcHome, Path flinkHome) {
        return normalize(cdcHome) + "|" + normalize(flinkHome);
    }

    private static String normalize(Path path) {
        return path == null ? "-" : path.toAbsolutePath().normalize().toString();
    }

    private static Entry create(Path cdcHome, Path flinkHome) {
        try {
            List<Path> jars = new ArrayList<>();
            jars.addAll(listJars(cdcHome));
            if (flinkHome != null) {
                jars.addAll(listJars(flinkHome));
            }
            if (jars.isEmpty()) {
                return Entry.failed("CDC 依赖目录下没有 jar：" + cdcHome);
            }
            java.net.URL[] urls = new java.net.URL[jars.size()];
            for (int i = 0; i < jars.size(); i++) {
                urls[i] = jars.get(i).toUri().toURL();
            }
            ClassLoader created = new java.net.URLClassLoader(urls, ClassLoader.getPlatformClassLoader());
            // 先确认关键类真的在，否则"加载成功但一用就炸"会变成误导性的错误信息
            Class.forName("org.apache.flink.cdc.runtime.parser.TransformParser", false, created);
            return Entry.ok(created);
        } catch (IOException | ClassNotFoundException | RuntimeException e) {
            return Entry.failed("加载 CDC 依赖失败：" + describe(e));
        }
    }

    private static List<Path> listJars(Path home) throws IOException {
        if (home == null || !Files.isDirectory(home)) {
            return List.of();
        }
        Path lib = Files.isDirectory(home.resolve("lib")) ? home.resolve("lib") : home;
        try (Stream<Path> stream = Files.list(lib)) {
            return stream.filter(path -> path.getFileName().toString().endsWith(".jar"))
                    .sorted(Comparator.comparing(Path::toString))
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
