package com.dataark.server.task.engine;

import com.dataark.server.common.api.ApiException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 保存点路径的校验与预检（B14，见 ADR-0026）。
 *
 * <p>为什么平台要做这件事：保存点路径最终由 **Flink** 读写，平台只透传。但透传有两个坑，
 * 而且都在生产上真实发生过：
 * <ol>
 *   <li><b>写错 scheme 或漏配插件</b>：提交时不报错，作业起来才抛
 *       {@code ClassNotFoundException: org.apache.hadoop.fs.FileSystem} 之类，
 *       此时已经凌晨三点，且错误信息离"该装什么插件"很远；</li>
 *   <li><b>路径根本不存在</b>：恢复时 Flink 报 "Savepoint ... does not exist"，
 *       但从平台侧看不出是路径写错还是文件被清理了。</li>
 * </ol>
 *
 * <p>所以这里做两件有边界的事：
 * <ul>
 *   <li><b>格式校验</b>（一定能做）：scheme 白名单 + 基本结构，写错立刻 400；</li>
 *   <li><b>可达性预检</b>（分情况）：{@code file://} 平台能读，就真的查目录与 {@code _metadata}；
 *       分布式文件系统平台没有对应客户端，就**如实说"无法预检"**，并检查 Flink 插件目录，
 *       把"缺插件"提前暴露成可行动的报错，而不是假装成功。</li>
 * </ul>
 *
 * <p>特别注意：<b>不假装验证</b>。分布式路径的预检结果里 {@code checked=false}，
 * 调用方（以及 UI）必须能区分"检查过且没问题"和"没能力检查"。
 */
public final class SavepointPaths {

    /** 支持的 scheme → 需要的 Flink 插件目录名前缀（null 表示内置，无需插件）。 */
    private static final Map<String, String> SCHEMES = Map.ofEntries(
            Map.entry("file", ""),
            Map.entry("hdfs", "flink-fs-hadoop"),
            Map.entry("viewfs", "flink-fs-hadoop"),
            Map.entry("s3", "flink-s3-fs-hadoop"),
            Map.entry("s3a", "flink-s3-fs-hadoop"),
            Map.entry("oss", "flink-oss-fs-hadoop"),
            Map.entry("cosn", "flink-cos-fs-hadoop"),
            Map.entry("wasb", "flink-azure-fs-hadoop"),
            Map.entry("wasbs", "flink-azure-fs-hadoop"),
            Map.entry("abfs", "flink-azure-fs-hadoop"),
            Map.entry("abfss", "flink-azure-fs-hadoop"),
            Map.entry("gs", "flink-gs-fs-hadoop"));

    private SavepointPaths() {
    }

    /**
     * 预检结果。
     *
     * @param checked 平台是否**真的**检查了内容（false 表示没能力检查，不是"检查通过"）
     * @param usable  是否确认可用；仅在 {@code checked=true} 时有意义
     * @param detail  可读说明（成功与失败都写清依据）
     */
    public record Preflight(boolean checked, boolean usable, String detail) {

        /** 拼进 run 的消息里，让 UI 与审计都能看到这次预检的强度。 */
        String describe() {
            return detail;
        }
    }

    /**
     * 校验并规范化保存点路径；不合法直接 400。
     *
     * <p>刻意要求**必须带 scheme**：裸路径（{@code /tmp/savepoints/x}）在 Flink 里会被解释成
     * 本地文件，但它和 {@code file:///tmp/...} 在容器/多机环境下语义完全不同，
     * 让用户显式写出来，比事后猜"为什么 TaskManager 找不到文件"要好。
     */
    public static String requireValid(String raw) {
        if (raw == null || raw.isBlank()) {
            throw ApiException.badRequest("保存点路径不能为空");
        }
        String value = raw.trim();
        if (!value.equals(raw)) {
            throw ApiException.badRequest("保存点路径首尾不能有空白字符");
        }
        if (value.chars().anyMatch(Character::isISOControl)) {
            throw ApiException.badRequest("保存点路径包含控制字符");
        }
        int colon = value.indexOf(':');
        if (colon <= 0) {
            throw ApiException.badRequest(
                    "保存点路径必须带 scheme（如 file:///data/savepoints、hdfs://nn:8020/flink/sp、"
                            + "s3://bucket/flink/sp）；裸路径在不同机器/容器下含义不同，平台不做猜测");
        }
        String scheme = value.substring(0, colon).toLowerCase(Locale.ROOT);
        if (!SCHEMES.containsKey(scheme)) {
            throw ApiException.badRequest("不支持的保存点 scheme：" + scheme
                    + "；支持：" + String.join("/", SCHEMES.keySet().stream().sorted().toList()));
        }
        String rest = value.substring(colon + 1);
        // file: 允许 file:/abs 与 file:///abs 两种写法；分布式一律要求 //authority...
        if (scheme.equals("file")) {
            String path = rest.startsWith("//") ? rest.substring(2) : rest;
            if (path.isBlank()) {
                throw ApiException.badRequest("file 保存点路径缺少实际路径部分");
            }
            return value;
        }
        if (!rest.startsWith("//") || rest.length() <= 2) {
            throw ApiException.badRequest(
                    scheme + " 保存点路径必须是 " + scheme + "://<authority>/<path> 形式");
        }
        return value;
    }

    /**
     * 预检保存点路径。
     *
     * @param raw       已通过 {@link #requireValid} 的路径
     * @param flinkHome Flink 安装目录（用于检查 {@code plugins/}）；可为空
     */
    public static Preflight preflight(String raw, Path flinkHome) {
        String value = requireValid(raw);
        String scheme = schemeOf(value);
        String plugin = SCHEMES.get(scheme);

        if (scheme.equals("file")) {
            return preflightLocal(value);
        }
        if (plugin == null || plugin.isBlank()) {
            return new Preflight(false, true, "该 scheme 无需 Flink 插件，平台无法读取其内容，交由 Flink 校验");
        }
        if (flinkHome == null) {
            return new Preflight(false, true,
                    "未配置 dataark.engine.flink-home，无法预检 Flink 文件系统插件；已交由 Flink 校验");
        }
        Path plugins = flinkHome.resolve("plugins");
        if (!Files.isDirectory(plugins)) {
            return new Preflight(false, false,
                    "Flink 插件目录不存在：" + plugins + "；" + scheme + " 保存点需要 " + plugin
                            + " 插件（放到 $FLINK_HOME/plugins/ 下），否则作业启动时才会报找不到文件系统");
        }
        boolean found;
        try (var children = Files.list(plugins)) {
            found = children.anyMatch(child -> {
                String name = child.getFileName().toString();
                return Files.isDirectory(child) && name.startsWith(pluginSuffix(plugin));
            });
        } catch (Exception e) {
            return new Preflight(false, true,
                    "无法读取插件目录（" + e.getMessage() + "），已交由 Flink 校验");
        }
        if (!found) {
            return new Preflight(false, false,
                    "Flink 缺少 " + scheme + " 文件系统插件：" + plugin + "；"
                            + "请把 " + plugin + "-<flink版本>.jar 解压到 $FLINK_HOME/plugins/"
                            + pluginSuffix(plugin) + "/ 后重启集群，否则恢复会在作业启动阶段失败");
        }
        return new Preflight(false, true,
                "已确认 Flink 侧存在 " + scheme + " 插件；平台无法读取该文件系统内容，"
                        + "保存点是否有效由 Flink 校验");
    }

    /**
     * 本地路径预检：真的查目录、真的看 {@code _metadata}。
     *
     * <p>Flink 保存点目录的标志文件是 {@code _metadata}（state 文件在子目录）。
     * 只判"目录存在"不够——空目录同样是错的，恢复时才会失败。
     */
    private static Preflight preflightLocal(String value) {
        Path path = toLocalPath(value);
        if (!Files.exists(path)) {
            return new Preflight(true, false, "本地保存点路径不存在：" + path);
        }
        if (!Files.isDirectory(path)) {
            return new Preflight(true, false, "本地保存点路径不是目录：" + path);
        }
        Path metadata = path.resolve("_metadata");
        if (!Files.isRegularFile(metadata)) {
            return new Preflight(true, false,
                    "本地目录缺少 Flink 保存点标志文件 _metadata：" + path
                            + "（可能不是保存点目录，或只有空的子目录）");
        }
        return new Preflight(true, true, "本地保存点已确认存在：" + path);
    }

    /**
     * {@code file:///a/b}、{@code file:/a/b}、Windows 的 {@code file:///C:/a/b} → 本地路径。
     *
     * <p>必须走 URI 解析，不能简单去掉 {@code file://}：Windows 盘符形式
     * {@code file:///C:/data/sp} 去掉前缀后会变成 {@code /C:/data/sp}（非法路径）。
     * 这个坑是单元测试在 Windows 上暴露出来的。
     */
    public static Path toLocalPath(String value) {
        try {
            return Path.of(java.net.URI.create(value));
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest(
                    "file 保存点路径无法解析为本地路径：" + value + "（路径中的空格等字符需转义）");
        }
    }

    public static String schemeOf(String value) {
        int colon = value.indexOf(':');
        return colon <= 0 ? "" : value.substring(0, colon).toLowerCase(Locale.ROOT);
    }

    /** Flink 插件目录名不含 {@code flink-} 前缀与 {@code -fs-hadoop} 后缀，如 {@code s3-fs-hadoop}。 */
    private static String pluginSuffix(String plugin) {
        return plugin.replaceFirst("^flink-", "");
    }

    /** 支持的 scheme 列表（文档与错误信息共用）。 */
    public static List<String> supportedSchemes() {
        return SCHEMES.keySet().stream().sorted().toList();
    }

    /** 保存点目录（停止时的 targetDirectory）同样校验；为空表示用 Flink 默认目录。 */
    public static Optional<String> validTargetDirectory(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(requireValid(raw));
    }
}
