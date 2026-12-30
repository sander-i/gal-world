// SPDX-License-Identifier: MIT
package io.github.sander_i.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.sander_i.i18n.I18n;
import io.github.sander_i.platform.ArtifactDownloader;
import io.github.sander_i.update.ReleaseClient;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.utils.BoundedInputStream;
import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.jar.JarFile;
import java.util.zip.GZIPInputStream;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.*;

/** Resolves and validates an auth package before the running module is touched. */
final class AuthModulePackages {
    private static final String MANIFEST = "release-manifest.json";
    private static final int MAX_MANIFEST = 512 * 1024;
    private static final long MAX_JAR = 128L * 1024 * 1024;
    private static final long MAX_ARCHIVE = MAX_JAR + 2 * MAX_MANIFEST;
    private final Path archive, unpacked;
    private final String version, file;
    private final ObjectMapper json;
    private final ReleaseClient releases;
    private final ArtifactDownloader downloader;

    AuthModulePackages(Path root, String version, ObjectMapper json, ReleaseClient releases, ArtifactDownloader downloader) {
        this.version = version;
        this.json = json;
        this.releases = releases;
        this.downloader = downloader;
        file = "moeshelf-auth-" + version + ".jar";
        Path folder = root.resolve("lib/auth");
        archive = folder.resolve("moeshelf-auth-" + version + ".tar.gz");
        unpacked = folder.resolve(version);
    }

    boolean local() { return Files.exists(archive, NOFOLLOW_LINKS) || Files.exists(unpacked, NOFOLLOW_LINKS); }
    void describe(Map<String, Object> info) {
        info.put("targetVersion", version);
        info.put("packageFile", file);
        info.put("packagePath", archive.toString());
        info.put("offlinePackage", local());
    }

    void install(String source, String packagePath, Path part, Consumer<String> progress) throws Exception {
        if (source == null) source = local() ? "local" : "remote";
        if (!Set.of("remote", "local", "path").contains(source)) throw new AuthProblem(400, I18n.t("无效的登录模块安装来源"));
        if (!"path".equals(source) && packagePath != null && !packagePath.isBlank()) throw invalidPath();
        switch (source) {
            case "remote" -> {
                progress.accept(I18n.t("正在读取当前版本的发布清单"));
                var assets = releases.moduleAssets("v" + version, file);
                if (assets == null) throw mismatch();
                downloader.fetchRelease(assets.jar(), file, hash(assets.manifest()), part, releases, progress);
                verifyJar(part);
            }
            case "local" -> {
                progress.accept(I18n.t("正在校验本地登录模块安装包"));
                if (Files.exists(archive, NOFOLLOW_LINKS)) extract(archive, part);
                else if (Files.exists(unpacked, NOFOLLOW_LINKS)) stageUnpacked(part);
                else throw new AuthProblem(409, I18n.t("本地安装包不完整，请检查 {0}", archive));
            }
            case "path" -> {
                progress.accept(I18n.t("正在校验本地登录模块安装包"));
                importArchive(packagePath, part, progress);
            }
            default -> throw new AuthProblem(400, I18n.t("无效的登录模块安装来源"));
        }
    }

    private void stageUnpacked(Path part) throws IOException {
        Path manifest = unpacked.resolve(MANIFEST), jar = unpacked.resolve(file);
        if (!Files.isDirectory(unpacked, NOFOLLOW_LINKS) || !Files.isRegularFile(manifest, NOFOLLOW_LINKS)
                || !Files.isRegularFile(jar, NOFOLLOW_LINKS) || Files.size(manifest) > MAX_MANIFEST
                || Files.size(jar) > MAX_JAR) throw invalidPackage();
        Files.copy(jar, part, REPLACE_EXISTING);
        verifyLocal(part, hash(Files.readString(manifest)));
    }

    private void importArchive(String input, Path part, Consumer<String> progress) throws Exception {
        Path source;
        try {
            if (input == null || !input.endsWith(".tar.gz")) throw invalidPath();
            source = Path.of(input);
            if (!source.isAbsolute() || !Files.isRegularFile(source, NOFOLLOW_LINKS)) throw invalidPath();
            source = source.toRealPath();
        } catch (InvalidPathException | IOException e) { throw invalidPath(); }
        try {
            if (Files.exists(archive, NOFOLLOW_LINKS) && Files.isSameFile(source, archive)) {
                extract(archive, part);
                return;
            }
        } catch (IOException e) { throw invalidPath(); }
        var before = Files.readAttributes(source, BasicFileAttributes.class, NOFOLLOW_LINKS);
        if (!before.isRegularFile() || before.size() > MAX_ARCHIVE) throw invalidPath();
        Files.createDirectories(archive.getParent());
        Path temp = Files.createTempFile(archive.getParent(), "auth-", ".part");
        try {
            try (var in = Files.newInputStream(source, NOFOLLOW_LINKS); var out = Files.newOutputStream(temp)) {
                var bounded = new BoundedInputStream(in, MAX_ARCHIVE + 1);
                if (bounded.transferTo(out) > MAX_ARCHIVE) throw invalidPackage();
            }
            extract(temp, part);
            progress.accept(I18n.t("校验通过，正在移入指定目录"));
            Files.move(temp, archive, ATOMIC_MOVE, REPLACE_EXISTING);
            try {
                var after = Files.readAttributes(source, BasicFileAttributes.class, NOFOLLOW_LINKS);
                if (!after.isRegularFile() || !Objects.equals(before.fileKey(), after.fileKey())
                        || !before.lastModifiedTime().equals(after.lastModifiedTime())
                        || Files.mismatch(source, archive) != -1) {
                    progress.accept(I18n.t("已安装，原路径的文件已更改或无法删除，请手动检查"));
                } else Files.delete(source);
            } catch (IOException e) { progress.accept(I18n.t("已安装，原路径的文件已更改或无法删除，请手动检查")); }
        } finally { Files.deleteIfExists(temp); }
    }

    private void extract(Path input, Path part) {
        String expected = null;
        boolean jarFound = false;
        try {
            if (!Files.isRegularFile(input, NOFOLLOW_LINKS) || Files.size(input) > MAX_ARCHIVE) throw invalidPackage();
            try (var raw = Files.newInputStream(input, NOFOLLOW_LINKS);
                 var gzip = new GZIPInputStream(new BufferedInputStream(raw));
                 var bounded = new BoundedInputStream(gzip, MAX_ARCHIVE + 1);
                 var tar = new TarArchiveInputStream(bounded)) {
                for (var entry = tar.getNextEntry(); entry != null; entry = tar.getNextEntry()) {
                    if (!entry.isCheckSumOK() || entry.isSparse() || (entry.getLinkFlag() != '0' && entry.getLinkFlag() != 0)
                            || entry.getSize() <= 0) throw invalidPackage();
                    if (entry.getName().equals(version + "/" + file) && !jarFound && entry.getSize() <= MAX_JAR) {
                        try (var out = Files.newOutputStream(part)) {
                            if (tar.transferTo(out) != entry.getSize()) throw invalidPackage();
                        }
                        jarFound = true;
                    } else if (entry.getName().equals(version + "/" + MANIFEST) && expected == null
                            && entry.getSize() <= MAX_MANIFEST) {
                        expected = hash(new String(tar.readNBytes((int) entry.getSize()), java.nio.charset.StandardCharsets.UTF_8));
                    } else throw invalidPackage();
                }
                if (!jarFound || expected == null) throw invalidPackage();
            }
        } catch (IOException | IllegalArgumentException e) { throw invalidPackage(); }
        verifyLocal(part, expected);
    }

    private String hash(String contents) {
        if (contents == null) throw mismatch();
        try {
            var manifest = json.readTree(contents);
            if (manifest == null) throw mismatch();
            var module = manifest.path("modules").path("auth");
            String hash = module.path("sha256").asText();
            if (!version.equals(manifest.path("version").asText()) || !version.equals(module.path("version").asText())
                    || !file.equals(module.path("file").asText()) || !hash.matches("[a-fA-F0-9]{64}")) throw mismatch();
            return hash;
        } catch (IOException e) { throw mismatch(); }
    }
    private void verifyLocal(Path part, String expected) {
        if (!ArtifactDownloader.sha256Matches(part, expected)) throw new AuthProblem(409, I18n.t("模块下载或 SHA256 校验失败"));
        verifyJar(part);
    }
    private void verifyJar(Path part) {
        try (var jar = new JarFile(part.toFile())) {
            var manifest = jar.getManifest();
            if (manifest == null || !version.equals(manifest.getMainAttributes().getValue("Implementation-Version"))
                    || !"io.github.sander_i.auth.AuthApplication".equals(manifest.getMainAttributes().getValue("Start-Class"))
                    || jar.getEntry("BOOT-INF/classes/io/github/sander_i/auth/AuthApplication.class") == null) throw invalidPackage();
        } catch (IOException e) { throw invalidPackage(); }
    }
    private static AuthProblem invalidPath() { return new AuthProblem(400, I18n.t("请填写服务器上可读取的 .tar.gz 安装包绝对路径")); }
    private static AuthProblem invalidPackage() { return new AuthProblem(409, I18n.t("登录模块安装包损坏或与当前门户版本不匹配")); }
    private static AuthProblem mismatch() { return new AuthProblem(409, I18n.t("当前发布清单缺少匹配的登录模块")); }
}
