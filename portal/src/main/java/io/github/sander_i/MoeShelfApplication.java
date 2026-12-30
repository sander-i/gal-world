/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 sander
 */

package io.github.sander_i;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

@SpringBootApplication
@org.springframework.scheduling.annotation.EnableScheduling
public class MoeShelfApplication implements ApplicationRunner {

    private final io.github.sander_i.service.PlaytimeService playtime;

    public MoeShelfApplication(io.github.sander_i.service.PlaytimeService playtime) {
        this.playtime = playtime;
    }

    public static void main(String[] args) throws IOException {
        io.github.sander_i.config.LegacyMigration.applyAliases(System.getenv(), System.getProperties());
        String root = io.github.sander_i.config.LegacyMigration.resolveRoot(
                System.getenv(), System.getProperties(), Path.of(System.getProperty("user.home")));
        io.github.sander_i.config.LegacyMigration.migrateDatabase(Path.of(root));
        // H2 不会自动创建父目录，启动前先建好
        Files.createDirectories(Path.of(root, "data", "portal"));
        Files.createDirectories(Path.of(root, "games"));
        SpringApplication.run(MoeShelfApplication.class, args);
    }

    /** 门户重启时结算上次遗留的进行中记录，避免时长一直虚增 */
    @Override
    public void run(ApplicationArguments args) {
        playtime.closeAllOpen();
    }
}
