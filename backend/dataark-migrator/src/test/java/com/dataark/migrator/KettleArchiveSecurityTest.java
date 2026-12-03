package com.dataark.migrator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 压缩包安全测试（AGENTS.md 红线：阻止 Zip Slip / 压缩炸弹）。
 */
class KettleArchiveSecurityTest {

    /** 造一个 zip：条目名 → 内容。 */
    private static byte[] zip(Map<String, byte[]> entries) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out, StandardCharsets.UTF_8)) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
                zip.closeEntry();
            }
        }
        return out.toByteArray();
    }

    private static byte[] ktr(String name) {
        return ("<?xml version=\"1.0\"?><transformation><name>" + name + "</name></transformation>")
                .getBytes(StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("Zip Slip：条目名带 ../../ 被拒绝（即便本实现不落盘，也要显式拒绝）")
    void rejectsZipSlipTraversal() throws Exception {
        byte[] archive = zip(Map.of("../../etc/cron.d/evil.ktr", ktr("evil")));

        assertThatThrownBy(() -> KettleArchive.read(archive))
                .isInstanceOf(KettleException.class)
                .hasMessageContaining("Zip Slip");
    }

    @Test
    @DisplayName("Zip Slip：绝对路径与盘符同样被拒绝")
    void rejectsAbsolutePaths() throws Exception {
        assertThatThrownBy(() -> KettleArchive.read(zip(Map.of("/tmp/evil.ktr", ktr("x")))))
                .isInstanceOf(KettleException.class)
                .hasMessageContaining("绝对路径");
        assertThatThrownBy(() -> KettleArchive.read(zip(Map.of("C:/Windows/evil.ktr", ktr("x")))))
                .isInstanceOf(KettleException.class)
                .hasMessageContaining("绝对路径");
    }

    @Test
    @DisplayName("Zip Slip：反斜杠路径（Windows 变体）被拒绝")
    void rejectsBackslashPaths() throws Exception {
        assertThatThrownBy(() -> KettleArchive.read(zip(Map.of("..\\..\\evil.ktr", ktr("x")))))
                .isInstanceOf(KettleException.class);
    }

    @Test
    @DisplayName("压缩炸弹：单条目解压后超过上限被拒（不写盘、直接中断）")
    void rejectsEntryBomb() throws Exception {
        byte[] big = new byte[KettleArchive.MAX_ENTRY_BYTES + 1024];
        byte[] archive = zip(Map.of("bomb.ktr", big));

        assertThatThrownBy(() -> KettleArchive.read(archive))
                .isInstanceOf(KettleException.class)
                .extracting("code").isEqualTo("TOO_LARGE");
    }

    @Test
    @DisplayName("条目数超过上限被拒")
    void rejectsTooManyEntries() throws Exception {
        java.util.Map<String, byte[]> entries = new java.util.LinkedHashMap<>();
        for (int i = 0; i < KettleArchive.MAX_ENTRIES + 1; i++) {
            entries.put("f" + i + ".ktr", ktr("t" + i));
        }

        assertThatThrownBy(() -> KettleArchive.read(zip(entries)))
                .isInstanceOf(KettleException.class)
                .hasMessageContaining("条目数");
    }

    @Test
    @DisplayName("嵌套压缩包被拒（避免递归炸弹）")
    void rejectsNestedArchive() throws Exception {
        byte[] archive = zip(Map.of("inner.zip", new byte[] {1, 2, 3}));

        assertThatThrownBy(() -> KettleArchive.read(archive))
                .isInstanceOf(KettleException.class)
                .hasMessageContaining("嵌套压缩包");
    }

    @Test
    @DisplayName("非 kjb/ktr 条目被忽略；全是无关文件时给出可读错误")
    void ignoresUnrelatedEntries() throws Exception {
        assertThatThrownBy(() -> KettleArchive.read(zip(Map.of("readme.txt", new byte[] {1}))))
                .isInstanceOf(KettleException.class)
                .hasMessageContaining("没有 .kjb/.ktr")
                .extracting(error -> ((KettleException) error).code())
                .isEqualTo("UNSUPPORTED_FILE");
    }

    @Test
    @DisplayName("合法 zip：只取出 kjb/ktr，忽略其它条目")
    void readsKettleEntries() throws Exception {
        byte[] archive = zip(Map.of(
                "job.kjb", ktr("job"),
                "trans.ktr", ktr("trans"),
                "notes.md", new byte[] {1}));

        Map<String, byte[]> files = KettleArchive.read(archive);

        assertThat(files).containsOnlyKeys("job.kjb", "trans.ktr");
        assertThat(new String(files.get("trans.ktr"), StandardCharsets.UTF_8)).contains("<name>trans</name>");
    }
}
