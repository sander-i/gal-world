/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 sander
 */

package io.github.sander_i.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.sander_i.auth.CurrentUser;
import io.github.sander_i.config.PathConfig;
import io.github.sander_i.domain.Game;
import io.github.sander_i.i18n.I18n;
import io.github.sander_i.repo.GameRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * 存档备份 / 切换（恢复）。
 *
 * 设计原则（防把游戏搞坏）:
 *  1. 备份只读源目录，绝不改动游戏存档本身
 *  2. 切换（恢复）前自动对**当前**存档再做一次 pre-restore 快照，恢复错了能回退
 *  3. 恢复前必须确认会话已停止 —— 游戏在跑时写盘会与解压冲突
 *  4. 解压前校验归档成员，拒绝绝对路径与 ".."，防止写到游戏目录外
 *  5. 恢复采用「先解到临时目录 → 校验 → 覆盖」，解压失败不会留下半截存档
 *
 * 每份备份的标签、描述、类型写在同名 sidecar（`<archive>.tar.gz.json`）里。
 * 老备份没有 sidecar，仍从文件名解析，不影响列表与切换。
 */
@Service
public class SaveService {

    private static final Logger log = LoggerFactory.getLogger(SaveService.class);
    private static final DateTimeFormatter TS =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault());

    /** 手动备份 */
    public static final String KIND_MANUAL = "MANUAL";
    /** 游戏导入时或账号首次启动时留存的原始存档 */
    public static final String KIND_ORIGINAL = "ORIGINAL";
    /** 切换 / 恢复前自动快照 */
    public static final String KIND_PRE_RESTORE = "PRE_RESTORE";

    private static final List<String> KINDS =
            List.of(KIND_MANUAL, KIND_ORIGINAL, KIND_PRE_RESTORE);

    /** 约定的存档目录名，存在几个就备份几个 */
    private static final List<String> SAVE_DIR_NAMES =
            List.of("savedata_cn", "savedata_jp", "savedata", "save");

    private final PathConfig paths;
    private final GameRepository repo;
    private final ObjectMapper mapper = new ObjectMapper();

    public SaveService(PathConfig paths, GameRepository repo) {
        this.paths = paths;
        this.repo = repo;
    }

    public record SaveArchive(String name, String label, String description, String kind,
                              long sizeBytes, Instant createdAt) {
    }

    /** sidecar 内容；字段直接对应 JSON，不用 Map 是为了类型稳定 */
    public static class ArchiveMeta {
        public String label = "";
        public String description = "";
        public String kind = KIND_MANUAL;
        public String createdAt = "";
    }

    // 同一游戏的检查、目录替换、会话启停必须在同一把锁内完成。
    private static final Map<String, Object> LOCKS = new ConcurrentHashMap<>();
    public static Object gameLock(String gameId) {
        return LOCKS.computeIfAbsent(gameId, ignored -> new Object());
    }

    private SaveWorkspace workspace(String gameId) {
        return new SaveWorkspace(paths, gameId);
    }

    public String owner(String gameId) {
        try {
            return workspace(gameId).owner();
        } catch (IOException e) {
            throw new IllegalStateException(I18n.t("无法确认游戏存档归属"), e);
        }
    }

    public boolean owns(String gameId, String user) {
        try {
            return Objects.equals(owner(gameId), user);
        } catch (IllegalArgumentException | IllegalStateException e) {
            return false;
        }
    }

    /** 调用方在游戏锁内确认了会话已停止。绝不以工作目录中的未知进度初始化新账号。 */
    void activate(String gameId, String user) throws IOException {
        var work = workspace(gameId);
        var names = resolveSaveDirNames(gameId);
        if (user != null && Files.notExists(work.progress(user))) {
            Path backups = backupRoot(gameId, user);
            SaveArchive existing = originalAt(backups);
            Path initial = existing == null ? initialize(gameId, names, backups) : backups.resolve(existing.name());
            SaveFiles.copy(initial, work.progress(user));
        }
        work.activate(user, names);
    }

    private Path initialize(String gameId, List<String> names, Path backups) throws IOException {
        Path legacy = backupRoot(gameId, null);
        SaveArchive imported = originalAt(legacy);
        Path target = backups.resolve(TS.format(Instant.now()) + "_initial.tar.gz");
        if (imported == null) {
            SaveFiles.capture(paths.gameDir(gameId), List.of(), target);
        } else {
            SaveFiles.initialize(legacy.resolve(imported.name()), names, target);
        }
        ArchiveMeta meta = new ArchiveMeta();
        meta.kind = KIND_ORIGINAL;
        meta.label = I18n.t("原始存档");
        meta.createdAt = Instant.now().toString();
        writeMeta(target, meta);
        return target;
    }

    /** 仅返回本账号进度里的条目名称，不读取其他账号正在使用的工作目录。 */
    public List<Path> saveDirs(String gameId) throws IOException {
        synchronized (gameLock(gameId)) {
            String user = CurrentUser.accountId();
            Path root = paths.gameDir(gameId);
            var names = resolveSaveDirNames(gameId);
            if (!Objects.equals(owner(gameId), user)) {
                Path progress = workspace(gameId).progress(user);
                if (!Files.isRegularFile(progress)) return List.of();
                return SaveFiles.contents(progress, names).stream().map(root::resolve).toList();
            }
            List<Path> items = new ArrayList<>();
            for (String name : names) {
                Path path = SaveFiles.checked(root, name);
                if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) items.add(path);
            }
            return items;
        }
    }

    /** 游戏目录本身，供控制器计算存档目录的相对展示名 */
    public Path gameDirOf(String gameId) {
        return paths.gameDir(gameId);
    }

    /** 生效的存档目录名（相对游戏目录）：用户配置优先，未配置时用默认约定 */
    public List<String> saveDirNames(String gameId) {
        return resolveSaveDirNames(gameId);
    }

    /** 设置存档目录名（相对游戏目录，逗号分隔）。空列表则清除配置，回到默认约定 */
    public List<String> setSaveDirs(String gameId, List<String> dirs) {
        Game game = repo.findById(gameId)
                .orElseThrow(() -> new IllegalArgumentException(I18n.t("没有这个游戏: {0}", gameId)));
        Path root = paths.gameDir(gameId).toAbsolutePath().normalize();
        String normalized = dirs == null ? "" : String.join(",", dirs.stream()
                .map(SaveService::normalizeRelDir)
                .filter(s -> !s.isEmpty())
                .filter(s -> insideGameDir(root, s))
                .distinct()
                .toList());
        game.setSaveDirs(normalized.isEmpty() ? null : normalized);
        repo.save(game);
        return resolveSaveDirNames(gameId);
    }

    /**
     * 归一化用户给的相对目录：允许子目录（如 {@code SteamEmu/Saves}），
     * 但拒绝绝对路径与任何 {@code ..} 片段。
     */
    private static String normalizeRelDir(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim().replace('\\', '/');
        if (s.isEmpty() || s.startsWith("/") || s.contains(":") || s.contains(",")) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        for (String p : s.split("/")) {
            if (p.isEmpty() || ".".equals(p) || "..".equals(p) || p.startsWith(".moeshelf-")
                    || p.endsWith(".moeshelf-old") || "game.env".equalsIgnoreCase(p)) {
                return "";
            }
            parts.add(p);
        }
        return String.join("/", parts);
    }

    /** 解析后必须仍在游戏目录内，挡住符号链接与拼接出来的越界路径 */
    private static boolean insideGameDir(Path root, String rel) {
        Path p = root.resolve(rel).normalize();
        return p.startsWith(root) && !p.equals(root);
    }

    private static long sizeOf(Path p) {
        try {
            return Files.size(p);
        } catch (IOException e) {
            return 0;
        }
    }

    /** 浏览游戏目录下的内容，供「手动选择存档目录」用。relPath 为空时列游戏根目录 */
    public Map<String, Object> listFiles(String gameId, String relPath) throws IOException {
        Path root = paths.gameDir(gameId).toAbsolutePath().normalize();
        Path target = relPath == null || relPath.isEmpty() ? root : SaveFiles.checked(root, relPath.replace('\\', '/'));
        if (!target.startsWith(root) || !Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException(I18n.t("目录不存在: {0}", relPath));
        }
        List<Map<String, Object>> entries = new ArrayList<>();
        try (Stream<Path> s = Files.list(target)) {
            for (Path p : s.sorted().toList()) {
                if (Files.isSymbolicLink(p) || p.getFileName().toString().startsWith(".moeshelf-")) continue;
                entries.add(Map.of(
                        "name", p.getFileName().toString(),
                        "dir", Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS),
                        "size", sizeOf(p)
                ));
            }
        }
        return Map.of("path", relPath == null ? "" : relPath, "entries", entries);
    }

    private List<String> resolveSaveDirNames(String gameId) {
        String configured = repo == null ? null
                : repo.findById(gameId).map(Game::getSaveDirs).orElse(null);
        if (configured == null || configured.isBlank()) {
            return SAVE_DIR_NAMES;
        }
        List<String> names = Arrays.stream(configured.split(","))
                .map(SaveService::normalizeRelDir)
                .filter(s -> !s.isEmpty()).distinct().toList();
        // 同时选择了目录和它下面的文件时，只搬一次父目录。
        return names.isEmpty() ? SAVE_DIR_NAMES : names.stream().filter(name -> names.stream()
                .noneMatch(other -> !other.equals(name) && Path.of(name).startsWith(other))).toList();
    }

    public Path backupRoot(String gameId) {
        return backupRoot(gameId, CurrentUser.accountId());
    }

    private Path backupRoot(String gameId, String user) {
        if (user != null) return workspace(gameId).profile(user).resolve("backups");
        return paths.dataDir().resolve("backups").resolve("saves").resolve(gameId);
    }

    /** 创建备份，返回归档路径。label 会做文件名净化。 */
    public Path backup(String gameId, String label) throws IOException {
        return backup(gameId, label, "", KIND_MANUAL);
    }

    /** 创建备份并写入标签 / 描述 / 类型。 */
    public Path backup(String gameId, String label, String description, String kind)
            throws IOException {
        synchronized (gameLock(gameId)) {
            return backupLocked(gameId, label, description, kind, false);
        }
    }

    private Path backupLocked(String gameId, String label, String description, String kind, boolean allowEmpty)
            throws IOException {
        List<Path> dirs = saveDirs(gameId);
        if (dirs.isEmpty() && !allowEmpty) {
            throw new IllegalStateException(
                    I18n.t("游戏目录下没有找到存档目录（{0}）",
                            String.join("/", SAVE_DIR_NAMES)));
        }
        Path root = backupRoot(gameId);
        Files.createDirectories(root);

        String safeKind = normalizeKind(kind);
        String safeLabel = sanitizeLabel(label);
        String base = TS.format(Instant.now());
        if (!safeLabel.isEmpty()) {
            base = base + "_" + safeLabel;
        }
        Path archive = root.resolve(base + ".tar.gz");
        // 同一秒内多次备份会重名，追加序号避免覆盖已有归档
        int n = 1;
        while (Files.exists(archive)) {
            archive = root.resolve(base + "-" + n + ".tar.gz");
            n++;
        }

        String user = CurrentUser.accountId();
        if (Objects.equals(owner(gameId), user)) {
            SaveFiles.capture(paths.gameDir(gameId), resolveSaveDirNames(gameId), archive);
        } else {
            SaveFiles.copy(workspace(gameId).progress(user), archive);
        }

        ArchiveMeta meta = new ArchiveMeta();
        meta.label = displayLabel(label);
        meta.description = sanitizeDescription(description);
        meta.kind = safeKind;
        meta.createdAt = Instant.now().toString();
        try {
            writeMeta(archive, meta);
        } catch (IOException e) {
            // 元数据写失败不影响备份本身，列表会退回从文件名解析
            log.warn("写入存档元数据失败 {}: {}", archive, e.toString());
        }
        log.info("存档已备份 {} -> {}", gameId, archive);
        return archive;
    }

    /** 修改备份的标签 / 描述；类型与创建时间保持不变 */
    public SaveArchive updateMeta(String gameId, String archiveName,
                                  String label, String description) throws IOException {
        Path archive = resolveArchive(backupRoot(gameId), archiveName);
        if (!Files.isRegularFile(archive)) {
            throw new IllegalArgumentException(I18n.t("备份不存在: {0}", archiveName));
        }
        ArchiveMeta meta = readMeta(archive);
        if (meta == null) {
            // 老备份：从文件名补齐，保证写入后列表字段稳定
            SaveArchive old = describe(archive);
            meta = new ArchiveMeta();
            meta.kind = old.kind();
            meta.createdAt = old.createdAt().toString();
        }
        meta.label = displayLabel(label);
        meta.description = sanitizeDescription(description);
        writeMeta(archive, meta);
        return describe(archive);
    }

    public List<SaveArchive> list(String gameId) throws IOException {
        return listAt(backupRoot(gameId));
    }

    private List<SaveArchive> listAt(Path root) throws IOException {
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        try (Stream<Path> s = Files.list(root)) {
            return s.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .filter(p -> p.getFileName().toString().endsWith(".tar.gz"))
                    .map(this::describe)
                    .sorted(Comparator.comparing(SaveArchive::createdAt).reversed())
                    .toList();
        }
    }

    /** 是否已有导入时留存的原始存档（重复接入不重复留底） */
    public boolean hasOriginal(String gameId) throws IOException {
        return list(gameId).stream().anyMatch(a -> KIND_ORIGINAL.equals(a.kind()));
    }

    /** 必须由会话锁内的调用方先确认游戏已停止。 */
    public SaveArchive restore(String gameId, String archiveName) throws IOException {
        return restore(gameId, archiveName, true);
    }

    public SaveArchive restore(String gameId, String archiveName, boolean snapshotCurrent) throws IOException {
        synchronized (gameLock(gameId)) {
            Path archive = resolveArchive(backupRoot(gameId), archiveName);
            if (!Files.isRegularFile(archive, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalArgumentException(I18n.t("备份不存在: {0}", archiveName));
            }
            var work = workspace(gameId);
            var names = resolveSaveDirNames(gameId);
            work.recover(names);
            String user = CurrentUser.accountId();
            boolean live = Objects.equals(work.owner(), user);
            // 账号存档不接受跳过保护性快照。无登录模式兼容旧调用。
            if (snapshotCurrent || user != null) {
                backupLocked(gameId, I18n.t("切换前进度"),
                        I18n.t("切换存档时自动保存的当前进度"), KIND_PRE_RESTORE, true);
                prunePreRestore(gameId, archiveName);
            }
            if (live) {
                SaveFiles.install(paths.gameDir(gameId), names, archive);
            } else {
                // 未挂载的存档只替换该账号的进度文件，工作目录保持不变。
                SaveFiles.contents(archive, names);
                SaveFiles.copy(archive, work.progress(user));
            }
            writeCurrent(gameId, archiveName);
            return describe(archive);
        }
    }

    /** 当前生效的存档备份名；从未切换过则返回空串 */
    public String currentArchive(String gameId) {
        Path marker = currentMarker(gameId);
        try {
            String v = Files.readString(marker, java.nio.charset.StandardCharsets.UTF_8).trim();
            // 备份被删掉后标记失效，避免页面指向不存在的条目
            return !v.isEmpty() && Files.isRegularFile(resolveArchive(backupRoot(gameId), v), LinkOption.NOFOLLOW_LINKS) ? v : "";
        } catch (IOException | IllegalArgumentException e) {
            return "";
        }
    }

    private void writeCurrent(String gameId, String archiveName) {
        Path marker = currentMarker(gameId);
        try {
            Files.createDirectories(marker.getParent());
            Files.writeString(marker, archiveName + System.lineSeparator(),
                    java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException e) {
            // 标记写失败不影响切换本身，只是页面不会高亮
            log.warn("写入当前存档标记失败 {}: {}", marker, e.toString());
        }
    }

    /** 当前存档标记文件放在备份目录旁边，跟着备份一起删干净 */
    private Path currentMarker(String gameId) {
        String user = CurrentUser.accountId();
        if (user != null) return workspace(gameId).profile(user).resolve("current");
        return paths.dataDir().resolve("backups").resolve("saves").resolve(gameId + ".current");
    }

    /**
     * 删除一份备份。
     *
     * 两类备份不允许删除：
     *  - 「原始存档」（{@link #KIND_ORIGINAL}）：导入游戏时留的底，玩家把游戏玩坏、
     *    存档全部丢失后唯一能回到初始状态的东西；
     *  - 「当前正在游玩的那份」：删掉它，游戏目录里的实际存档就失去了对应的备份锚点，
     *    页面上也没法再判断当前进度来自哪份备份。要删先切到别的存档。
     *
     * 前端同样隐藏删除按钮，这里再挡一道，防止直接调接口绕过。
     */
    public void delete(String gameId, String archiveName) throws IOException {
        Path archive = resolveArchive(backupRoot(gameId), archiveName);
        if (!Files.isRegularFile(archive)) {
            throw new IllegalArgumentException(I18n.t("备份不存在: {0}", archiveName));
        }
        if (KIND_ORIGINAL.equals(describe(archive).kind())) {
            throw new IllegalStateException(I18n.t("原始存档不可删除：它是游戏导入时的初始状态，"
                    + "存档全部丢失时靠它恢复"));
        }
        if (archiveName.equals(currentArchive(gameId))) {
            throw new IllegalStateException(I18n.t("当前正在游玩的存档不可删除："
                    + "请先切换到其它存档，再删除这一份"));
        }
        // 没有原始存档兜底时，最后一份备份就是唯一能回退的东西，不能删
        List<SaveArchive> all = list(gameId);
        boolean hasOriginal = all.stream().anyMatch(a -> KIND_ORIGINAL.equals(a.kind()));
        long remaining = all.stream().filter(a -> !a.name().equals(archiveName)).count();
        if (!hasOriginal && remaining == 0) {
            throw new IllegalStateException(I18n.t("至少要保留一份存档备份：这个游戏没有原始存档，"
                    + "删掉最后一份就没有任何可回退的状态了"));
        }
        Files.deleteIfExists(archive);
        Files.deleteIfExists(metaPath(archive));
    }

    /**
     * 只保留最新一份 pre-restore 快照。
     *
     * 切换必须留一份「切换前的进度」当退路，但不需要保留历史上每一份 ——
     * 那样跑几次切换就堆出上百 MB。这里删掉除最新之外的全部。
     *
     * 不走 {@link #delete}：那条路径有「当前游玩中不可删」「最后一份不可删」
     * 的业务约束，清理内部快照不该受它们影响（也不该因为约束失败而中断切换）。
     *
     * @param restoreTarget 本次正在恢复的备份名，无论如何都要保留
     */
    private void prunePreRestore(String gameId, String restoreTarget) throws IOException {
        String current = currentArchive(gameId);
        List<SaveArchive> stale = list(gameId).stream()
                .filter(a -> KIND_PRE_RESTORE.equals(a.kind()))
                .filter(a -> !a.name().equals(current))
                .filter(a -> !a.name().equals(restoreTarget))
                .sorted(Comparator.comparing(SaveArchive::createdAt).reversed())
                .skip(1)
                .toList();
        for (SaveArchive a : stale) {
            Path p = backupRoot(gameId).resolve(a.name());
            try {
                Files.deleteIfExists(p);
                Files.deleteIfExists(metaPath(p));
                log.debug("清理旧快照 {}", a.name());
            } catch (IOException e) {
                log.warn("清理旧快照失败 {}: {}", a.name(), e.toString());
            }
        }
    }

    /** 原始存档（导入时留底）；没有则返回 null */
    public SaveArchive originalArchive(String gameId) throws IOException {
        return originalAt(backupRoot(gameId));
    }

    private SaveArchive originalAt(Path root) throws IOException {
        return listAt(root).stream()
                .filter(a -> KIND_ORIGINAL.equals(a.kind()))
                .findFirst().orElse(null);
    }

    /** 备份文件路径；下载用。只做路径解析，不保证文件存在 */
    public Path archiveOf(String gameId, String archiveName) {
        return resolveArchive(backupRoot(gameId), archiveName);
    }

    // ---- helpers ----

    private Path resolveArchive(Path root, String name) {
        // 只允许备份目录下的普通文件名，挡住路径穿越
        String base = Path.of(name).getFileName().toString();
        if (!base.equals(name) || !base.endsWith(".tar.gz") || base.contains("..") || base.contains("\\")
                || base.contains(":") || Files.isSymbolicLink(root.resolve(base))) {
            throw new IllegalArgumentException(I18n.t("非法的备份名: {0}", name));
        }
        return root.resolve(base);
    }

    private SaveArchive describe(Path archive) {
        String fn = archive.getFileName().toString().replace(".tar.gz", "");
        String label = "";
        int us = fn.indexOf('_');
        if (us > 0) {
            label = fn.substring(us + 1);
        }
        Instant created;
        try {
            created = Instant.from(TS.parse(fn.substring(0, 15)));
        } catch (Exception e) {
            created = Instant.EPOCH;
        }

        ArchiveMeta meta = readMeta(archive);
        String description = "";
        String kind = label.startsWith("pre-restore") ? KIND_PRE_RESTORE : KIND_MANUAL;
        if (meta != null) {
            if (meta.label != null && !meta.label.isBlank()) {
                label = meta.label;
            }
            description = meta.description == null ? "" : meta.description;
            kind = normalizeKind(meta.kind);
            if (meta.createdAt != null && !meta.createdAt.isBlank()) {
                try {
                    created = Instant.parse(meta.createdAt);
                } catch (RuntimeException ignored) {
                    // 元数据时间非法时沿用文件名里的时间
                }
            }
        }
        long size = 0;
        try {
            size = Files.size(archive);
        } catch (IOException ignored) {
            // 列表展示不因单文件读取失败而整体失败
        }
        return new SaveArchive(archive.getFileName().toString(), label, description, kind, size, created);
    }

    private Path metaPath(Path archive) {
        return archive.resolveSibling(archive.getFileName().toString() + ".json");
    }

    private ArchiveMeta readMeta(Path archive) {
        Path p = metaPath(archive);
        if (!Files.isRegularFile(p)) {
            return null;
        }
        try {
            return mapper.readValue(p.toFile(), ArchiveMeta.class);
        } catch (IOException e) {
            log.warn("读取存档元数据失败 {}: {}", p, e.toString());
            return null;
        }
    }

    private void writeMeta(Path archive, ArchiveMeta meta) throws IOException {
        Path target = metaPath(archive);
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        mapper.writeValue(tmp.toFile(), meta);
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String normalizeKind(String kind) {
        if (kind == null) {
            return KIND_MANUAL;
        }
        String k = kind.strip().toUpperCase(Locale.ROOT);
        return KINDS.contains(k) ? k : KIND_MANUAL;
    }

    private String sanitizeLabel(String label) {
        if (label == null) {
            return "";
        }
        String cleaned = label.strip()
                .replaceAll("[^\\p{L}\\p{N}_-]+", "-")
                .replaceAll("^-+|-+$", "");
        // 用净化后的长度截断，否则原始 label 较长时 substring 会越界
        return cleaned.length() > 40 ? cleaned.substring(0, 40) : cleaned;
    }

    private static String sanitizeDescription(String description) {
        if (description == null) {
            return "";
        }
        String cleaned = description.strip();
        return cleaned.length() > 500 ? cleaned.substring(0, 500) : cleaned;
    }

    /** 展示用标签保留空格与原文，只做长度限制；文件名另用 sanitizeLabel */
    private static String displayLabel(String label) {
        if (label == null) {
            return "";
        }
        String cleaned = label.strip();
        return cleaned.length() > 40 ? cleaned.substring(0, 40) : cleaned;
    }
}
