// SPDX-License-Identifier: MIT
package io.github.sander_i.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.sander_i.config.PathConfig;
import io.github.sander_i.deploy.DeploySecurity;
import io.github.sander_i.platform.OsKind;
import io.github.sander_i.service.SettingsService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.jar.JarFile;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Explicit integration run with -Dtest=AuthJarIT -Dauth.testJar=... after packaging auth. */
class AuthJarIT {
    @TempDir Path root;

    @Test void signInViaPortal() throws Exception {
        var json = new ObjectMapper();
        Path jar = Path.of(System.getProperty("auth.testJar"));
        String version;
        try (var zip = new JarFile(jar.toFile())) {
            version = zip.getManifest().getMainAttributes().getValue("Implementation-Version");
        }
        Path directory = Files.createDirectories(root.resolve("lib/auth").resolve(version));
        Files.copy(jar, directory.resolve(jar.getFileName()));
        Path manifest = jar.resolveSibling("release-manifest.json");
        if (Files.isRegularFile(manifest)) {
            Files.copy(manifest, directory.resolve("release-manifest.json"));
        } else {
            // Also allow running directly against the Maven output directory.
            var hash = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(jar));
            Files.writeString(directory.resolve("release-manifest.json"), """
                {"version":"%s","modules":{"auth":{"version":"%s","file":"%s","sha256":"%s"}}}
                """.formatted(version, version, jar.getFileName(), HexFormat.of().formatHex(hash)));
        }
        var paths = new PathConfig(root.toString());
        var process = new AuthProcess(json);
        var module = new AuthModuleService(paths, mock(SettingsService.class), json, null, null,
                process, version, OsKind.LINUX, Duration.ofSeconds(30));
        var gate = new AuthGate(module,new AuthSessionVerifier(json),json);
        var security = new DeploySecurity(paths,"test-deploy","127.0.0.1/32");
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new AuthController(gate,module,security),
                        new AuthUserAdminController(module,gate,security), new AuthModuleAdminController(module,security))
                .addInterceptors(gate).setControllerAdvice(new AuthErrors()).build();
        String credentials = json.writeValueAsString(java.util.Map.of(
                "username","Owner","password","temporary-test","remember",true));
        try {
            module.reconcile();
            String admin = "/api/admin/auth-module/";
            mvc.perform(post(admin + "install")).andExpect(status().isForbidden());
            mvc.perform(post(admin + "install").header(DeploySecurity.HEADER,"test-deploy"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.installed").value(true))
                    .andExpect(jsonPath("$.enabled").value(false)).andExpect(jsonPath("$.running").value(false));
            assertFalse(process.alive());
            mvc.perform(post(admin + "enable").header(DeploySecurity.HEADER,"test-deploy"))
                    .andExpect(status().isOk());
            assertTrue(module.running());
            mvc.perform(post(admin + "refresh").header(DeploySecurity.HEADER,"test-deploy"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.running").value(true));
            mvc.perform(post(admin + "install").header(DeploySecurity.HEADER,"test-deploy")
                    .contentType("application/json").content("{\"source\":\"local\",\"overwrite\":true}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(true))
                    .andExpect(jsonPath("$.running").value(true));
            mvc.perform(get("/api/auth/status")).andExpect(jsonPath("$.needsBootstrap").value(true));
            mvc.perform(post("/api/auth/bootstrap").contentType("application/json").content(credentials))
                    .andExpect(status().isForbidden());
            mvc.perform(post("/api/auth/bootstrap").header(DeploySecurity.HEADER,"test-deploy")
                    .contentType("application/json").content(credentials)).andExpect(status().isOk());
            mvc.perform(get("/api/auth/status")).andExpect(jsonPath("$.needsBootstrap").value(false));
            mvc.perform(post("/api/auth/bootstrap").header(DeploySecurity.HEADER,"test-deploy")
                    .contentType("application/json").content(credentials)).andExpect(status().isConflict());
            var login = mvc.perform(post("/api/auth/login").secure(true).contentType("application/json")
                    .content(credentials)).andExpect(status().isOk()).andExpect(jsonPath("$.accessToken").doesNotExist())
                    .andReturn().getResponse();
            String cookies = login.getHeaders("Set-Cookie").stream().map(c -> c.split(";")[0])
                    .collect(java.util.stream.Collectors.joining("; "));
            var me = mvc.perform(get("/api/auth/me").header("Cookie",cookies)).andExpect(jsonPath("$.role").value("ADMIN"))
                    .andReturn().getResponse();
            String owner = json.readTree(me.getContentAsByteArray()).required("id").asText();
            mvc.perform(post("/api/admin/auth/users").header("Cookie",cookies).header("X-MoeShelf-CSRF","1")
                    .contentType("application/json").content("""
                            {"username":"partner","password":"temporary-test","role":"ADMIN"}
                            """)).andExpect(status().isOk());
            mvc.perform(get("/api/admin/auth/users").header("Cookie",cookies))
                    .andExpect(jsonPath("$.length()").value(2))
                    .andExpect(jsonPath("$[?(@.initialAdmin == true)].id").value(org.hamcrest.Matchers.contains(owner)));
            mvc.perform(patch("/api/admin/auth/users/" + owner).header("Cookie",cookies).header("X-MoeShelf-CSRF","1")
                    .contentType("application/json").content("{\"enabled\":false}")).andExpect(status().isConflict());
            mvc.perform(delete("/api/admin/auth/users/" + owner).header(DeploySecurity.HEADER,"test-deploy"))
                    .andExpect(status().isConflict());
            mvc.perform(post("/api/auth/refresh").header("Cookie",cookies)).andExpect(status().isOk());
            mvc.perform(post("/api/auth/refresh").header("Cookie",cookies)).andExpect(status().isUnauthorized());
            mvc.perform(get("/api/auth/me").header("Cookie",cookies)).andExpect(status().isUnauthorized());
            var challenge = mvc.perform(post(admin + "uninstall").header(DeploySecurity.HEADER,"test-deploy"))
                    .andExpect(status().isConflict()).andReturn().getResponse();
            assertTrue(module.running());
            String confirmation = json.readTree(challenge.getContentAsByteArray()).required("confirmToken").asText();
            mvc.perform(post(admin + "uninstall").header(DeploySecurity.HEADER,"test-deploy")
                    .contentType("application/json").content(json.writeValueAsBytes(java.util.Map.of("confirmToken", confirmation))))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.installed").value(false));
            assertFalse(process.alive());
            assertFalse(Files.exists(root.resolve("modules/auth")));
            mvc.perform(post(admin + "refresh").header(DeploySecurity.HEADER,"test-deploy"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.installed").value(false));
            module.operate("install",false,"localhost");
            module.operate("enable",false,"localhost");
            mvc.perform(get("/api/auth/status")).andExpect(jsonPath("$.needsBootstrap").value(false));
            mvc.perform(get("/api/auth/me").header("Cookie",cookies)).andExpect(status().isUnauthorized());
        } finally {
            module.close();
        }
        assertFalse(process.alive());
        String output = Files.readString(paths.logsDir().resolve("auth-module.log"));
        assertFalse(output.contains("temporary-test") || output.contains(module.signingSecret()));
    }
}
