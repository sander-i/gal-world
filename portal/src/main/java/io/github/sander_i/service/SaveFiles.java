// SPDX-License-Identifier: MIT
package io.github.sander_i.service;

import io.github.sander_i.i18n.I18n;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.*;

/** 工作目录与独立存档之间的 I/O。所有归档沿用 tar.gz，空归档代表尚未生成游戏进度。 */
final class SaveFiles {
    private SaveFiles() {}

    static Path checked(Path root, String name) throws IOException {
        Path path = root.resolve(name).normalize();
        if (!path.startsWith(root) || path.equals(root) || name.startsWith("/") || name.contains(":")
                || Arrays.asList(name.split("/")).contains("..")) {
            throw invalid(name);
        }
        Path part = root;
        for (Path child : root.relativize(path)) {
            part = part.resolve(child);
            if (Files.isSymbolicLink(part)) throw invalid(name);
        }
        return path;
    }

    private static IOException invalid(String name) {
        return new IOException(I18n.t("归档包含越界路径: {0}", name));
    }

    interface Writer { void write(Path temp) throws IOException; }

    static void atomicWrite(Path target, Writer writer) throws IOException {
        Files.createDirectories(target.getParent());
        Path tmp = Files.createTempFile(target.getParent(), ".save-", ".tmp");
        try {
            writer.write(tmp);
            try {
                Files.move(tmp, target, REPLACE_EXISTING, ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    static void copy(Path src, Path dst) throws IOException {
        atomicWrite(dst, tmp -> Files.copy(src, tmp, REPLACE_EXISTING));
    }

    static void capture(Path root, List<String> names, Path archive) throws IOException {
        atomicWrite(archive, tmp -> {
            try (var out = new TarArchiveOutputStream(new GZIPOutputStream(Files.newOutputStream(tmp)), "UTF-8")) {
                out.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
                out.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX);
                for (String name : names) {
                    Path item = checked(root, name);
                    if (Files.notExists(item, NOFOLLOW_LINKS)) continue;
                    try (var walk = Files.walk(item)) {
                        for (Path path : walk.toList()) {
                            String rel = root.relativize(path).toString().replace('\\', '/');
                            if (!Files.isRegularFile(path, NOFOLLOW_LINKS) && !Files.isDirectory(path, NOFOLLOW_LINKS)) {
                                throw invalid(rel);
                            }
                            var entry = new TarArchiveEntry(path, rel, NOFOLLOW_LINKS);
                            out.putArchiveEntry(entry);
                            if (!entry.isDirectory()) Files.copy(path, out);
                            out.closeArchiveEntry();
                        }
                    }
                }
            }
        });
    }

    private enum ReadMode { LIST, INSTALL, INITIAL }

    /** 先完整校验导入备份，再按当前路径生成个人初始存档。失败时不留下可被下次启动复用的坏副本。 */
    static void initialize(Path archive, List<String> names, Path target) throws IOException {
        Files.createDirectories(target.getParent());
        Path tmp = Files.createTempDirectory(target.getParent(), ".initial-");
        try {
            read(archive, names, tmp, ReadMode.INITIAL);
            capture(tmp, names, target);
        } finally {
            cleanup(tmp);
        }
    }

    static Set<String> contents(Path archive, List<String> names) throws IOException {
        return read(archive, names, archive.getParent(), ReadMode.LIST);
    }

    private static Set<String> read(Path archive, List<String> names, Path tmp, ReadMode mode) throws IOException {
        Set<String> found = new LinkedHashSet<>();
        try (var gzip = new GZIPInputStream(Files.newInputStream(archive));
             var tar = new TarArchiveInputStream(gzip, "UTF-8")) {
            TarArchiveEntry entry;
            while ((entry = tar.getNextEntry()) != null) {
                String rel = entry.getName().replace('\\', '/');
                if (entry.isSymbolicLink() || entry.isLink() || entry.isBlockDevice()
                        || entry.isCharacterDevice() || entry.isFIFO() || !(entry.isDirectory() || entry.isFile())
                        || !entry.isCheckSumOK()) throw invalid(rel);
                Path path = checked(tmp, rel);
                String item = names.stream().filter(n -> path.startsWith(tmp.resolve(n))).findFirst().orElse(null);
                if (item == null) {
                    // 只有首次初始化允许忽略已取消选择的条目，路径、类型和校验和仍须全部合法。
                    if (mode == ReadMode.INITIAL) continue;
                    if (entry.isDirectory() && names.stream().anyMatch(n -> tmp.resolve(n).startsWith(path))) continue;
                    throw invalid(rel);
                }
                found.add(item);
                if (mode == ReadMode.LIST) continue;
                if (entry.isDirectory()) Files.createDirectories(path);
                else {
                    Files.createDirectories(path.getParent());
                    Files.copy(tar, path);
                }
            }
            // 读完尾部，确保 gzip 校验失败不会触发目录替换。
            gzip.transferTo(java.io.OutputStream.nullOutputStream());
        }
        return found;
    }

    /** 同分区暂存整批旧条目。新进度缺少的条目也要移走，避免上个账号的文件残留。 */
    static void install(Path root, List<String> names, Path archive) throws IOException {
        Path stage = Files.createTempDirectory(root, ".moeshelf-restore-");
        boolean rollbackFailed = false;
        try {
            Path incoming = Files.createDirectory(stage.resolve("new"));
            Path previous = Files.createDirectory(stage.resolve("old"));
            read(archive, names, incoming, ReadMode.INSTALL);
            List<String> moved = new ArrayList<>();
            try {
                for (String name : names) {
                    Path target = checked(root, name);
                    Path old = previous.resolve(name);
                    if (Files.exists(target, NOFOLLOW_LINKS)) {
                        Files.createDirectories(old.getParent());
                        Files.move(target, old);
                    }
                    moved.add(name);
                    Path src = incoming.resolve(name);
                    if (Files.exists(src, NOFOLLOW_LINKS)) {
                        Files.createDirectories(target.getParent());
                        Files.move(src, target);
                    }
                }
            } catch (IOException failure) {
                Collections.reverse(moved);
                for (String name : moved) {
                    try {
                        Path target = root.resolve(name);
                        if (Files.exists(target, NOFOLLOW_LINKS)) Files.move(target, incoming.resolve(name));
                        Path old = previous.resolve(name);
                        if (Files.exists(old, NOFOLLOW_LINKS)) Files.move(old, target);
                    } catch (IOException e) {
                        rollbackFailed = true;
                        failure.addSuppressed(e);
                    }
                }
                throw failure;
            }
        } finally {
            if (!rollbackFailed) cleanup(stage);
        }
    }

    static void cleanup(Path dir) {
        try (var walk = Files.walk(dir)) {
            for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        } catch (IOException e) {
            LoggerFactory.getLogger(SaveFiles.class).warn("清理临时存档目录失败 {}", dir, e);
        }
    }
}
