package com.dataark.engine.flinksql;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FlinkSqlClasspathCacheTest {

    @AfterEach
    void clearCache() {
        FlinkSqlClasspathCache.clearForTests();
    }

    @Test
    @DisplayName("同一组目录复用同一个类加载器；不加载 flink-cdc-dist")
    void reusesLoaderForSameDirectories(@TempDir Path root) throws IOException {
        Path flinkLib = Files.createDirectories(root.resolve("flink/lib"));
        Path cdcLib = Files.createDirectories(root.resolve("cdc/lib"));
        Files.writeString(flinkLib.resolve("flink-dist.jar"), "");
        Files.writeString(cdcLib.resolve("flink-cdc-pipeline-connector-mysql.jar"), "");
        Files.writeString(cdcLib.resolve("flink-cdc-pipeline-connector-doris.jar"), "");
        Files.writeString(cdcLib.resolve("mysql-connector-j-8.4.0.jar"), "");
        Files.writeString(cdcLib.resolve("flink-cdc-dist-3.7.0-1.20.jar"), "");

        FlinkSqlClasspathCache.Entry first =
                FlinkSqlClasspathCache.entry(root.resolve("flink"), root.resolve("cdc"));
        FlinkSqlClasspathCache.Entry second =
                FlinkSqlClasspathCache.entry(root.resolve("flink"), root.resolve("cdc"));

        assertThat(first.available()).isTrue();
        assertThat(second.loader()).isSameAs(first.loader());
        assertThat(FlinkSqlClasspathCache.cachedSize()).isEqualTo(1);
    }

    @Test
    @DisplayName("缺少连接器或目录时返回不可用原因，而不是抛异常或假装可用")
    void missingDependenciesAreUnavailable(@TempDir Path root) throws IOException {
        Path flinkLib = Files.createDirectories(root.resolve("flink/lib"));
        Path cdcLib = Files.createDirectories(root.resolve("cdc/lib"));
        Files.writeString(flinkLib.resolve("flink-dist.jar"), "");
        Files.writeString(cdcLib.resolve("flink-cdc-pipeline-connector-mysql.jar"), "");

        FlinkSqlClasspathCache.Entry entry =
                FlinkSqlClasspathCache.entry(root.resolve("flink"), root.resolve("cdc"));
        assertThat(entry.available()).isFalse();
        assertThat(entry.unavailableReason()).contains("doris");
    }
}
