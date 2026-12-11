package com.dataark.engine.etl;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 类加载器缓存：同一组目录**只能有一个 loader**。
 *
 * <p>背景（P1 遗留问题）：实测每新建一个 {@code URLClassLoader} 会泄漏约 19 MB Metaspace /
 * 3100 个类，且 GC 回收不掉（CDC/Janino 静态缓存持有 loader 引用）。25 轮后 Metaspace 从
 * 0.6 MB 涨到 477.7 MB。所以"复用"必须是**进程级**保证，而不能指望调用方自觉。
 *
 * <p>本机没有 CDC jar，因此这里验证的是**缓存语义**（键归一化、失败也缓存、同键只建一次）；
 * "真的能编译"由 {@code tests/etl-l4/L4Check} 在真机上验证。
 */
class CdcClassLoaderCacheTest {

    @AfterEach
    void tearDown() {
        CdcClassLoaderCache.clearForTests();
    }

    @Test
    @DisplayName("同一组目录：两次取到的是同一个缓存条目，不会重复创建")
    void samePathsShareOneEntry() {
        Path missing = Path.of("/no/such/cdc/home");
        CdcClassLoaderCache.Entry first = CdcClassLoaderCache.entry(missing, null);
        CdcClassLoaderCache.Entry second = CdcClassLoaderCache.entry(missing, null);

        assertThat(first.available()).isFalse();
        assertThat(second).isSameAs(first);
        assertThat(CdcClassLoaderCache.cachedSize()).isEqualTo(1);
    }

    @Test
    @DisplayName("路径归一化：带冗余段的等价路径命中同一条缓存")
    void pathNormalization() {
        Path a = Path.of("/no/such/cdc/home");
        Path b = Path.of("/no/such/cdc/./home/../home");
        assertThat(CdcClassLoaderCache.cacheKey(a, null))
                .isEqualTo(CdcClassLoaderCache.cacheKey(b, null));
    }

    @Test
    @DisplayName("失败也要缓存：目录没有 jar 时给出原因，且不反复扫描")
    void failureIsCachedWithReason() {
        CdcClassLoaderCache.Entry entry = CdcClassLoaderCache.entry(Path.of("/no/such/dir"), null);
        assertThat(entry.available()).isFalse();
        assertThat(entry.unavailableReason()).contains("没有 jar");
        assertThat(CdcClassLoaderCache.entry(Path.of("/no/such/dir"), null)).isSameAs(entry);
    }

    @Test
    @DisplayName("不同目录是不同条目（不会把 A 的 loader 误用到 B）")
    void differentPathsAreDistinct() {
        CdcClassLoaderCache.entry(Path.of("/no/such/a"), null);
        CdcClassLoaderCache.entry(Path.of("/no/such/b"), null);
        assertThat(CdcClassLoaderCache.cachedSize()).isEqualTo(2);
    }

    @Test
    @DisplayName("validator 复用缓存：两个实例不会各建一个 loader")
    void validatorsShareCachedLoader() {
        Path missing = Path.of("/no/such/cdc/home");
        L4Validator first = new CdcClasspathL4Validator(missing, null);
        L4Validator second = new CdcClasspathL4Validator(missing, null);

        L4Result r1 = first.validateProjection(java.util.List.of(
                new L4Validator.ProjectionItem("ROUND(x, 2)", "c", SqlType.decimal(10, 2))),
                java.util.List.of(EtlColumn.notNull("x", SqlType.decimal(10, 4))));
        L4Result r2 = second.validateProjection(java.util.List.of(
                new L4Validator.ProjectionItem("ROUND(x, 2)", "c", SqlType.decimal(10, 2))),
                java.util.List.of(EtlColumn.notNull("x", SqlType.decimal(10, 4))));

        assertThat(r1.available()).isFalse();
        assertThat(r2.available()).isFalse();
        // 关键：两个实例只产生了一条缓存条目（而不是各建一个 loader）
        assertThat(CdcClassLoaderCache.cachedSize()).isEqualTo(1);
    }
}
