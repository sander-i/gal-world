/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 sander
 */

package io.github.sander_i.platform;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;

/**
 * 部署形态：宿主机直装（systemd + sudo）或容器内运行时（无 systemd、无 sudo）。
 *
 * 自动检测容器标记，并允许用环境变量 {@value #ENV} 强制覆盖（container / host）。
 * 非 Linux 平台只有宿主机形态；容器镜像仍是 Linux，Windows 不受影响。
 */
public enum RuntimeMode {
    HOST,
    CONTAINER;

    public static final String ENV = "MOESHELF_DEPLOY_MODE";

    public static RuntimeMode current() {
        return detect(System.getenv(), OsKind.current() == OsKind.LINUX,
                Files.exists(Path.of("/.dockerenv")),
                Files.exists(Path.of("/run/.containerenv")),
                readQuiet(Path.of("/proc/1/cgroup")),
                Files.isDirectory(Path.of("/var/run/secrets/kubernetes.io/serviceaccount")));
    }

    static RuntimeMode detect(Map<String, String> env, boolean linux, boolean dockerEnv,
                              boolean containerEnv, String cgroup, boolean kubernetes) {
        RuntimeMode forced = override(env.get(ENV));
        if (forced != null) {
            return forced;
        }
        if (!linux) {
            return HOST;
        }
        if (dockerEnv || containerEnv || kubernetes || looksLikeContainerCgroup(cgroup)) {
            return CONTAINER;
        }
        return HOST;
    }

    /** 无法识别的值回退自动检测，避免拼错环境变量把容器误判成宿主机以外的形态 */
    static RuntimeMode override(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "container", "docker", "podman", "k8s", "kubernetes", "libpod" -> CONTAINER;
            case "host", "native", "systemd", "bare-metal", "baremetal" -> HOST;
            default -> null;
        };
    }

    private static boolean looksLikeContainerCgroup(String cgroup) {
        if (cgroup == null || cgroup.isBlank()) {
            return false;
        }
        String s = cgroup.toLowerCase(Locale.ROOT);
        return s.contains("docker") || s.contains("kubepods") || s.contains("containerd")
                || s.contains("podman") || s.contains("libpod") || s.contains("lxc")
                || s.contains("gvisor") || s.contains("buildkit");
    }

    private static String readQuiet(Path p) {
        try {
            return Files.isReadable(p)
                    ? Files.readString(p, StandardCharsets.UTF_8) : "";
        } catch (IOException e) {
            return "";
        }
    }
}
