// SPDX-License-Identifier: MIT
package io.github.sander_i.service;

import io.github.sander_i.config.PathConfig;
import io.github.sander_i.i18n.I18n;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/**
 * 游戏只能读安装目录。owner 记录该目录中存档的归属，独立于观看租约及登录寿命。
 * 旧单机进度也作为一个独立槽位，在关闭游戏后放回原处。只有确认停服后才能切换。
 */
final class SaveWorkspace {
    private static final String LOCAL = "local";
    private static final String PENDING = "switching:";
    private final Path root;
    private final Path game;
    private final Path marker;

    SaveWorkspace(PathConfig paths, String gameId) {
        if (gameId == null || !gameId.matches("[a-zA-Z0-9][a-zA-Z0-9._-]*")) {
            throw new IllegalArgumentException(I18n.t("没有这个游戏: {0}", gameId));
        }
        root = paths.dataDir().resolve("saves").resolve(gameId);
        game = paths.gameDir(gameId);
        marker = root.resolve("owner");
    }

    Path profile(String user) {
        if (user != null && !user.matches("usr_[A-Z0-9]{1,16}")) {
            throw new IllegalArgumentException(I18n.t("无法确认游戏存档归属"));
        }
        return root.resolve(user == null ? LOCAL : user);
    }

    Path progress(String user) {
        return profile(user).resolve("progress.tar.gz");
    }

    private String readMarker() throws IOException {
        return Files.notExists(marker) ? LOCAL : Files.readString(marker).strip();
    }

    private String parseOwner(String value) throws IOException {
        if (LOCAL.equals(value)) return null;
        if (!value.matches("usr_[A-Z0-9]{1,16}")) throw new IOException(I18n.t("无法确认游戏存档归属"));
        return value;
    }

    String owner() throws IOException {
        return parseOwner(readMarker());
    }

    private void mark(String value) throws IOException {
        SaveFiles.atomicWrite(marker, tmp -> Files.writeString(tmp, value));
    }

    // 若上次写入中途断电，游戏还未启动。先从切换前的快照还原，绝不能把半套文件当成新进度。
    void recover(List<String> names) throws IOException {
        String value = readMarker();
        if (!value.startsWith(PENDING)) return;
        String previous = value.substring(PENDING.length());
        SaveFiles.install(game, names, progress(parseOwner(previous)));
        mark(previous);
    }

    void activate(String user, List<String> names) throws IOException {
        recover(names);
        String previous = owner();
        if (Objects.equals(previous, user)) return;
        SaveFiles.capture(game, names, progress(previous));
        String from = previous == null ? LOCAL : previous;
        mark(PENDING + from);
        try {
            SaveFiles.install(game, names, progress(user));
            mark(user == null ? LOCAL : user);
        } catch (IOException e) {
            try {
                recover(names);
            } catch (IOException recovery) {
                e.addSuppressed(recovery);
            }
            throw e;
        }
    }
}
