package com.dataark.migrator;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 安全读压缩包（防 Zip Slip / Zip 炸弹）。
 *
 * <p><b>关键设计：解压结果只放内存，从不落盘。** 这样即使条目名里带 {@code ../../}，
 * 也不存在「写到预期目录之外」的问题——Zip Slip 的前提是「按条目名写文件」。
 * 但我们仍然**显式校验并拒绝**这类名字：一是给用户明确错误，二是防止未来有人把它改成落盘实现。
 *
 * <p>限制（全部可配置常量）：
 * <ul>
 *   <li>条目数 ≤ {@link #MAX_ENTRIES}；</li>
 *   <li>单条目解压后 ≤ {@link #MAX_ENTRY_BYTES}；</li>
 *   <li>全部条目解压后 ≤ {@link #MAX_TOTAL_BYTES}（防压缩炸弹：小包解出几十 GB）；</li>
 *   <li>只接受 {@code .kjb} / {@code .ktr}；其它条目忽略并在报告里列出（不静默丢弃）；</li>
 *   <li>拒绝嵌套压缩包（避免递归炸弹）。</li>
 * </ul>
 */
public final class KettleArchive {

    public static final int MAX_ENTRIES = 200;
    public static final int MAX_ENTRY_BYTES = 5 * 1024 * 1024;
    public static final int MAX_TOTAL_BYTES = 20 * 1024 * 1024;

    private KettleArchive() {
    }

    /**
     * 读取压缩包内的 Kettle 文件。
     *
     * @param content 压缩包字节
     * @return 条目名 → 内容（顺序按 zip 内顺序）
     */
    public static Map<String, byte[]> read(byte[] content) {
        if (content == null || content.length == 0) {
            throw KettleException.malformed("压缩包为空");
        }
        Map<String, byte[]> files = new LinkedHashMap<>();
        List<String> ignored = new ArrayList<>();
        int entryCount = 0;
        long total = 0;

        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(content), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (++entryCount > MAX_ENTRIES) {
                    throw KettleException.tooLarge("压缩包条目数超过 " + MAX_ENTRIES + "，已拒绝");
                }
                String name = entry.getName();
                validateEntryName(name);

                if (entry.isDirectory()) {
                    continue;
                }
                String lower = name.toLowerCase(Locale.ROOT);
                if (lower.endsWith(".zip") || lower.endsWith(".gz") || lower.endsWith(".tar")) {
                    throw KettleException.insecure("不允许嵌套压缩包：" + name);
                }
                if (!lower.endsWith(".kjb") && !lower.endsWith(".ktr")) {
                    ignored.add(name);
                    continue;
                }

                byte[] bytes = readEntry(zip, name);
                total += bytes.length;
                if (total > MAX_TOTAL_BYTES) {
                    throw KettleException.tooLarge("压缩包解压后超过 "
                            + MAX_TOTAL_BYTES / 1024 / 1024 + "MB，疑似压缩炸弹，已拒绝");
                }
                files.put(name, bytes);
            }
        } catch (IOException e) {
            throw KettleException.malformed("压缩包读取失败：" + e.getMessage());
        }

        if (files.isEmpty()) {
            throw KettleException.unsupported("压缩包里没有 .kjb/.ktr 文件"
                    + (ignored.isEmpty() ? "" : "（忽略的条目：" + String.join(", ", ignored) + "）"));
        }
        return files;
    }

    /**
     * 校验条目名：拒绝绝对路径、盘符、上级目录穿越、反斜杠与空字节。
     *
     * <p>即便本实现不落盘，这一步也必须做——否则「路径安全」就只靠实现细节保证，改一行就退化。
     */
    static void validateEntryName(String name) {
        if (name == null || name.isBlank()) {
            throw KettleException.insecure("压缩包内存在空文件名条目");
        }
        String normalized = name.replace('\\', '/');
        if (!normalized.equals(name)) {
            throw KettleException.insecure("压缩包条目使用反斜杠路径（可疑）：" + name);
        }
        if (name.indexOf('\u0000') >= 0) {
            throw KettleException.insecure("压缩包条目包含空字节：" + name);
        }
        if (name.startsWith("/") || name.matches("^[A-Za-z]:.*")) {
            throw KettleException.insecure("压缩包条目是绝对路径：" + name);
        }
        for (String segment : name.split("/")) {
            if ("..".equals(segment)) {
                throw KettleException.insecure("压缩包条目包含上级目录穿越（Zip Slip）：" + name);
            }
        }
    }

    private static byte[] readEntry(ZipInputStream zip, String name) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int read;
        while ((read = zip.read(chunk)) != -1) {
            buffer.write(chunk, 0, read);
            if (buffer.size() > MAX_ENTRY_BYTES) {
                throw KettleException.tooLarge("条目 " + name + " 解压后超过 "
                        + MAX_ENTRY_BYTES / 1024 / 1024 + "MB，已拒绝");
            }
        }
        return buffer.toByteArray();
    }
}
