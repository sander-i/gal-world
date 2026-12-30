/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 sander
 */

package io.github.sander_i.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.Properties;

/**
 * 旧版名称（GALWORLD_* / gal-world）的启动兼容层。
 *
 * <p>只做最小迁移，避免破坏仍在运行的旧 systemd 单元：
 * 旧环境变量按前缀映射成新属性，旧默认目录 {@code ~/galworld} 在目标不存在时沿用，
 * 旧 H2 数据库文件在目标不存在时原地改名。完整目录/证书/单元迁移由 deploy.sh 负责。
 */
public final class LegacyMigration {

    private static final Logger log = LoggerFactory.getLogger(LegacyMigration.class);
    static final String LEGACY_PREFIX = "GALWORLD_";
    static final String NEW_PREFIX = "MOESHELF_";

    private LegacyMigration() {
    }

    /** 把 GALWORLD_* 环境变量和系统属性映射为 MOESHELF_*（新名已存在时不覆盖）。 */
    public static void applyAliases(Map<String, String> env, Properties props) {
        for (Map.Entry<String, String> e : env.entrySet()) {
            String key = e.getKey();
            if (key.startsWith(LEGACY_PREFIX)) {
                String target = NEW_PREFIX + key.substring(LEGACY_PREFIX.length());
                if (!env.containsKey(target) && props.getProperty(target) == null && e.getValue() != null) {
                    props.setProperty(target, e.getValue());
                }
            }
        }
        for (String name : props.stringPropertyNames()) {
            if (name.startsWith(LEGACY_PREFIX) && props.getProperty(NEW_PREFIX + name.substring(LEGACY_PREFIX.length())) == null) {
                props.setProperty(NEW_PREFIX + name.substring(LEGACY_PREFIX.length()), props.getProperty(name));
            }
        }
    }

    /**
     * 解析根目录：MOESHELF_ROOT > 旧 GALWORLD_ROOT > 已存在的 ~/moeshelf > 已存在的 ~/galworld > ~/moeshelf。
     */
    public static String resolveRoot(Map<String, String> env, Properties props, Path home) {
        String root = props.getProperty("MOESHELF_ROOT");
        if (root == null || root.isBlank()) {
            root = env.get("MOESHELF_ROOT");
        }
        if (root == null || root.isBlank()) {
            root = env.get(LEGACY_PREFIX + "ROOT");
        }
        if (root == null || root.isBlank()) {
            Path fresh = home.resolve("moeshelf");
            Path legacy = home.resolve("galworld");
            root = (!Files.exists(fresh) && Files.exists(legacy) ? legacy : fresh).toString();
        }
        props.setProperty("MOESHELF_ROOT", root);
        return root;
    }

    /** 旧数据库 gal-world.{mv,trace,lock}.db 原地改名为 moeshelf.*，目标存在则跳过。 */
    public static void migrateDatabase(Path root) {
        Path portal = root.resolve("data").resolve("portal");
        if (!Files.isDirectory(portal)) {
            return;
        }
        for (String suffix : new String[]{".mv.db", ".trace.db", ".lock.db"}) {
            Path src = portal.resolve("gal-world" + suffix);
            Path dst = portal.resolve("moeshelf" + suffix);
            if (!Files.isRegularFile(src) || Files.exists(dst)) {
                continue;
            }
            try {
                try {
                    Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE);
                } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                    Files.move(src, dst);
                }
                log.info("迁移旧数据库 {} → {}", src, dst);
            } catch (IOException e) {
                log.warn("迁移旧数据库失败 {}: {}", src, e.toString());
            }
        }
    }
}
