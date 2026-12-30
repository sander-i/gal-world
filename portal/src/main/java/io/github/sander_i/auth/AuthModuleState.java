// SPDX-License-Identifier: MIT
package io.github.sander_i.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.Base64;

record AuthModuleState(Status status, String version, int port, String moduleToken, String signingSecret) {
    enum Status { NOT_INSTALLED, INSTALLED, ENABLED, DISABLED }
    static final AuthModuleState EMPTY = new AuthModuleState(Status.NOT_INSTALLED, "", 0, "", "");

    static String secret() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    AuthModuleState start(int port) {
        return new AuthModuleState(Status.ENABLED, version, port, secret(),
                signingSecret.isEmpty() ? secret() : signingSecret);
    }

    AuthModuleState disable() {
        return new AuthModuleState(Status.DISABLED, version, 0, secret(), secret());
    }

    @Override public String toString() { return status + " " + version; }

    static void permissions(Path file, String mode) throws IOException {
        if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(mode));
        }
    }

    void save(Path directory, ObjectMapper mapper) throws IOException {
        Files.createDirectories(directory);
        Path temp = Files.createTempFile(directory, "state-", ".tmp");
        try {
            permissions(temp, "rw-------");
            mapper.writeValue(temp.toFile(), this);
            Files.move(temp, directory.resolve("state.json"), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
