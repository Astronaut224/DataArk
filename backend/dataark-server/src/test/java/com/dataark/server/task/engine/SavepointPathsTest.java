package com.dataark.server.task.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dataark.server.common.api.ApiException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 保存点路径校验与预检（B14）。
 *
 * <p>两条主线：
 * <ol>
 *   <li><b>格式校验必须有牙齿</b>：scheme 白名单、缺 scheme 拒绝、结构错误拒绝；</li>
 *   <li><b>预检不能撒谎</b>：本地路径要真查 {@code _metadata}；分布式路径平台读不了，
 *       就必须返回 {@code checked=false}（"没查" ≠ "查过没问题"），
 *       且缺 Flink 插件时要提前报出可行动的错。</li>
 * </ol>
 */
class SavepointPathsTest {

    @Test
    @DisplayName("合法的多 scheme 路径都能通过")
    void acceptsSupportedSchemes() {
        assertThat(SavepointPaths.requireValid("file:///tmp/savepoints/sp-1"))
                .isEqualTo("file:///tmp/savepoints/sp-1");
        assertThat(SavepointPaths.requireValid("file:/tmp/savepoints/sp-1"))
                .isEqualTo("file:/tmp/savepoints/sp-1");
        assertThat(SavepointPaths.requireValid("hdfs://nn:8020/flink/savepoints/sp-1"))
                .isEqualTo("hdfs://nn:8020/flink/savepoints/sp-1");
        assertThat(SavepointPaths.requireValid("s3://bucket/flink/sp-1")).isNotNull();
        assertThat(SavepointPaths.requireValid("s3a://bucket/flink/sp-1")).isNotNull();
        assertThat(SavepointPaths.requireValid("oss://bucket/flink/sp-1")).isNotNull();
        assertThat(SavepointPaths.requireValid("wasbs://container@account.blob.core.windows.net/sp"))
                .isNotNull();
    }

    @Test
    @DisplayName("裸路径被拒绝：必须显式写 scheme")
    void rejectsBarePath() {
        // 裸路径在 Flink 里是"本地文件"，但容器/多机环境下会变成"为什么 TaskManager 找不到"
        assertThatThrownBy(() -> SavepointPaths.requireValid("/tmp/savepoints/sp-1"))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("必须带 scheme");
        assertThatThrownBy(() -> SavepointPaths.requireValid("relative/path"))
                .isInstanceOf(ApiException.class);
    }

    @Test
    @DisplayName("未知 scheme、空值、结构错误、控制字符都被拒绝")
    void rejectsInvalid() {
        assertThatThrownBy(() -> SavepointPaths.requireValid(null))
                .hasMessageContaining("不能为空");
        assertThatThrownBy(() -> SavepointPaths.requireValid("   "))
                .hasMessageContaining("不能为空");
        assertThatThrownBy(() -> SavepointPaths.requireValid(" ftp://host/sp"))
                .hasMessageContaining("空白");
        assertThatThrownBy(() -> SavepointPaths.requireValid("ftp://host/sp"))
                .hasMessageContaining("不支持的保存点 scheme");
        // 分布式 scheme 必须有 authority
        assertThatThrownBy(() -> SavepointPaths.requireValid("hdfs:/flink/sp"))
                .hasMessageContaining("authority");
        assertThatThrownBy(() -> SavepointPaths.requireValid("hdfs://"))
                .hasMessageContaining("authority");
        assertThatThrownBy(() -> SavepointPaths.requireValid("file://"))
                .hasMessageContaining("缺少实际路径");
        assertThatThrownBy(() -> SavepointPaths.requireValid("file:///tmp/a\nb"))
                .hasMessageContaining("控制字符");
    }

    @Test
    @DisplayName("本地路径不存在 / 缺 _metadata：预检如实报告不可用")
    void localPreflightIsHonest(@TempDir Path tempDir) throws Exception {
        Path missing = tempDir.resolve("not-there");
        var absent = SavepointPaths.preflight(missing.toUri().toString(), null);
        assertThat(absent.checked()).isTrue();
        assertThat(absent.usable()).isFalse();
        assertThat(absent.detail()).contains("不存在");

        // 目录存在但没有 _metadata：空目录同样不是保存点，只判"存在"会放过这种错
        Path empty = Files.createDirectory(tempDir.resolve("empty"));
        var noMetadata = SavepointPaths.preflight(empty.toUri().toString(), null);
        assertThat(noMetadata.checked()).isTrue();
        assertThat(noMetadata.usable()).isFalse();
        assertThat(noMetadata.detail()).contains("_metadata");

        // 有 _metadata 才是真保存点
        Files.writeString(empty.resolve("_metadata"), "{}");
        var valid = SavepointPaths.preflight(empty.toUri().toString(), null);
        assertThat(valid.checked()).isTrue();
        assertThat(valid.usable()).isTrue();
        assertThat(valid.detail()).contains("已确认存在");
    }

    @Test
    @DisplayName("分布式路径：平台不假装检查过")
    void remotePreflightDoesNotClaimCheck(@TempDir Path flinkHome) throws Exception {
        // 没有任何插件目录
        var noPlugins = SavepointPaths.preflight("s3://bucket/flink/sp", flinkHome);
        assertThat(noPlugins.checked()).as("平台读不了 S3，绝不能声称检查过").isFalse();
        assertThat(noPlugins.usable()).isFalse();
        assertThat(noPlugins.detail()).contains("插件");

        // 有插件目录与插件子目录
        Path plugins = Files.createDirectory(flinkHome.resolve("plugins"));
        Files.createDirectory(plugins.resolve("s3-fs-hadoop"));
        var withPlugin = SavepointPaths.preflight("s3://bucket/flink/sp", flinkHome);
        assertThat(withPlugin.checked()).isFalse();
        assertThat(withPlugin.usable()).isTrue();
        assertThat(withPlugin.detail()).contains("由 Flink 校验");
    }

    @Test
    @DisplayName("缺插件时报错必须指出该装什么、装到哪（可行动）")
    void missingPluginIsActionable(@TempDir Path flinkHome) throws Exception {
        Path plugins = Files.createDirectory(flinkHome.resolve("plugins"));
        Files.createDirectory(plugins.resolve("some-other-plugin"));

        var hdfs = SavepointPaths.preflight("hdfs://nn:8020/flink/sp", flinkHome);
        assertThat(hdfs.usable()).isFalse();
        assertThat(hdfs.detail())
                .contains("flink-fs-hadoop")
                .contains("plugins/fs-hadoop");

        var s3 = SavepointPaths.preflight("s3://bucket/sp", flinkHome);
        assertThat(s3.detail()).contains("flink-s3-fs-hadoop").contains("plugins/s3-fs-hadoop");
    }

    @Test
    @DisplayName("file scheme 不需要 Flink 插件")
    void fileNeedsNoPlugin(@TempDir Path flinkHome) {
        var preflight = SavepointPaths.preflight("file:///tmp/sp", flinkHome);
        // 没配 flinkHome 也不影响 file 的检查
        assertThat(preflight.checked()).isTrue();
    }

    @Test
    @DisplayName("停止目录的可选校验：空值表示用 Flink 默认目录")
    void targetDirectoryOptional() {
        assertThat(SavepointPaths.validTargetDirectory(null)).isEmpty();
        assertThat(SavepointPaths.validTargetDirectory("  ")).isEmpty();
        assertThat(SavepointPaths.validTargetDirectory("hdfs://nn:8020/flink/sp")).isPresent();
        assertThatThrownBy(() -> SavepointPaths.validTargetDirectory("/tmp/sp"))
                .hasMessageContaining("必须带 scheme");
    }
}
