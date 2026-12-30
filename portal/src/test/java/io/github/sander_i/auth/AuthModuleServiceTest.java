// SPDX-License-Identifier: MIT
package io.github.sander_i.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.github.sander_i.config.PathConfig;
import io.github.sander_i.deploy.DeploySecurity;
import io.github.sander_i.platform.*;
import io.github.sander_i.service.SettingsService;
import io.github.sander_i.update.ReleaseClient;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AuthModuleServiceTest {
    @TempDir Path root;
    ObjectMapper json = new ObjectMapper();
    SettingsService settings = mock(SettingsService.class);
    ReleaseClient releases = mock(ReleaseClient.class);
    AuthProcess process = mock(AuthProcess.class);
    HttpServer server;
    AuthModuleService module;
    PathConfig paths;
    byte[] content;
    String url;

    AuthModuleService create(OsKind os) {
        return new AuthModuleService(paths, settings, json, releases, new ArtifactDownloader(paths, json, settings),
                process, "test", os, Duration.ofMillis(80));
    }

    static byte[] testJar() throws IOException {
        var out = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("META-INF/MANIFEST.MF"));
            zip.write(("Manifest-Version: 1.0\r\nImplementation-Version: test\r\n"
                    + "Start-Class: io.github.sander_i.auth.AuthApplication\r\n\r\n")
                    .getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("BOOT-INF/classes/io/github/sander_i/auth/AuthApplication.class"));
            zip.write(new byte[]{1, 2, 3});
            zip.closeEntry();
        }
        return out.toByteArray();
    }

    static byte[] tarGz(Map<String, byte[]> entries) throws IOException {
        var out = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(out); var tar = new TarArchiveOutputStream(gzip)) {
            for (var entry : entries.entrySet()) {
                var item = new TarArchiveEntry(entry.getKey());
                item.setSize(entry.getValue().length);
                tar.putArchiveEntry(item);
                tar.write(entry.getValue());
                tar.closeArchiveEntry();
            }
        }
        return out.toByteArray();
    }

    static String sha(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    String manifest(byte[] data) throws Exception {
        return """
                {"version":"test","modules":{"auth":{"version":"test","file":"moeshelf-auth-test.jar","sha256":"%s"}}}
                """.formatted(sha(data));
    }

    Map<String, byte[]> archiveEntries(String manifest) {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("test/moeshelf-auth-test.jar", content);
        entries.put("test/release-manifest.json", manifest.getBytes(StandardCharsets.UTF_8));
        return entries;
    }

    @BeforeEach void setup() throws Exception {
        content = testJar();
        paths = new PathConfig(root.toString());
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", e -> {
            e.sendResponseHeaders(200, content.length);
            e.getResponseBody().write(content);
            e.close();
        });
        server.start();
        when(settings.all()).thenReturn(Map.of());
        url = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
        String sha = sha(content);
        when(releases.moduleAssets("vtest","moeshelf-auth-test.jar")).thenReturn(new ReleaseClient.ModuleAssets("""
                {"version":"test","modules":{"auth":{"version":"test","file":"moeshelf-auth-test.jar","sha256":"%s"}}}
                """.formatted(sha), url));
        when(process.freePort()).thenReturn(1234);
        when(process.alive()).thenReturn(true);
        when(process.call(any(),eq("GET"),eq("health"),isNull(),isNull())).thenReturn(json.readTree("""
                {"ok":true,"version":"test","needsBootstrap":true}
                """));
        when(process.call(any(),eq("GET"),eq("sessions"),isNull(),isNull())).thenReturn(json.createArrayNode());
        module = create(OsKind.LINUX);
    }

    @AfterEach void cleanup() throws Exception { server.stop(0); module.close(); }

    void run(String op) { module.operate(op, false, "localhost"); }
    void run(String op, String source, String packagePath, boolean overwrite) {
        module.operate(op, false, "localhost", source, packagePath, overwrite);
    }

    @Test void installRejectsBadHashAndMissingModule() throws Exception {
        content[0] = 99;
        assertThrows(AuthProblem.class, () -> run("install"));
        try (var files = Files.list(root.resolve("modules/auth"))) { assertEquals(0,files.count()); }
        when(releases.moduleAssets(any(),any())).thenReturn(null);
        assertEquals(409,assertThrows(AuthProblem.class, () -> run("install")).status);
        assertFalse(module.enabled());
    }

    @Test void offlinePackageRequiresCompleteMatchingManifestAndHash() throws Exception {
        Path folder = Files.createDirectories(root.resolve("lib/auth/test"));
        String name = "moeshelf-auth-test.jar";
        String manifest = releases.moduleAssets("vtest", name).manifest();
        clearInvocations(releases);
        assertEquals(true, module.info(true).get("offlinePackage"));
        assertEquals(name, module.info(true).get("packageFile"));
        assertFalse(module.info(false).containsKey("offlinePackage"));
        assertEquals(409, assertThrows(AuthProblem.class, () -> run("install")).status);

        Path description = folder.resolve("release-manifest.json");
        Files.write(folder.resolve(name), content);
        for (String invalid : List.of(manifest.replaceFirst("test", "old"),
                manifest.replace("\"auth\":{\"version\":\"test\"", "\"auth\":{\"version\":\"old\""),
                manifest.replace(name, "../another.jar"), manifest.replaceFirst("[0-9a-f]{64}", "0".repeat(64)))) {
            Files.writeString(description, invalid);
            assertEquals(409, assertThrows(AuthProblem.class, () -> run("install")).status);
            assertEquals("NOT_INSTALLED", module.status());
            try (var files = Files.list(root.resolve("modules/auth"))) { assertEquals(0, files.count()); }
        }
        Files.writeString(description, manifest);
        run("install");
        assertEquals(409, assertThrows(AuthProblem.class, () -> run("install")).status);
        assertArrayEquals(content, Files.readAllBytes(root.resolve("modules/auth/auth.jar")));
        assertFalse(module.enabled());
        verify(process, never()).start(any(), any(), any(), any());
        run("uninstall");
        assertTrue(Files.isRegularFile(folder.resolve(name)));
        verifyNoInteractions(releases);
    }

    @Test void idempotenceReconcileAndDisable() throws Exception {
        run("install");
        verify(process,never()).start(any(),any(),any(),any());
        run("enable");
        run("enable");
        verify(process).start(any(),any(),any(),any());
        assertTrue(module.running());
        String secret = module.signingSecret();
        assertFalse(json.writeValueAsString(module.info(true)).contains(secret));
        module.close();
        module = create(OsKind.LINUX);
        module.reconcile();
        assertTrue(module.enabled());
        verify(process,timeout(3000).times(2)).start(any(),any(),any(),any());
        for (int i=0; i<100 && Boolean.TRUE.equals(module.info(true).get("busy")); i++) Thread.sleep(20);
        assertTrue(module.running());
        assertEquals(secret,module.signingSecret());
        run("disable");
        run("disable");
        assertFalse(module.enabled());
        assertNotEquals(secret,module.signingSecret());
    }

    @Test void purgeRequiresBoundConfirmation() throws Exception {
        run("install");
        Path file = Files.createDirectories(root.resolve("data/auth")).resolve("accounts");
        Files.writeString(file, "test");
        run("uninstall");
        assertTrue(Files.exists(file));
        assertFalse(Files.exists(root.resolve("modules/auth")));
        var req = new MockHttpServletRequest();
        var api = new AuthModuleAdminController(module, new DeploySecurity(paths, "deploy-test", "127.0.0.1/32"));
        assertThrows(SecurityException.class, () -> api.status(req));
        req.addHeader(DeploySecurity.HEADER, "deploy-test");
        var challenge = api.action("uninstall", null, req);
        assertEquals(409,challenge.getStatusCode().value());
        String token = (String)((Map<?,?>)challenge.getBody()).get("confirmToken");
        var challenge2 = api.action("uninstall",new AuthModuleAdminController.Options(true,token,null,null,false),req);
        assertTrue(Files.exists(file));
        String valid = (String)((Map<?,?>)challenge2.getBody()).get("confirmToken");
        api.action("uninstall",new AuthModuleAdminController.Options(true,valid,null,null,false),req);
        assertFalse(Files.exists(file));
    }

    @Test void missingEnabledJarKeepsProtectionUntilReinstalledAndStarted() throws Exception {
        run("install");
        run("enable");
        module.close();
        Files.delete(root.resolve("modules/auth/auth.jar"));
        module = create(OsKind.LINUX);
        module.reconcile();
        assertTrue(module.enabled());
        assertFalse(module.running());
        assertEquals(false, module.info(true).get("installed"));
        var gate = new AuthGate(module, new AuthSessionVerifier(json), json);
        assertEquals(503, gate.streamStatus(null));
        run("install");
        assertEquals(503, gate.streamStatus(null));
        run("enable");
        assertTrue(module.running());
        assertEquals(401, gate.streamStatus(null));
    }

    @Test void deadChildTimeoutAndOccupiedPort() throws Exception {
        run("install");
        run("enable");
        when(process.alive()).thenReturn(false);
        assertFalse(module.running());
        when(process.call(any(),any(),eq("health"),isNull(),isNull())).thenThrow(AuthProblem.unavailable());
        when(process.alive()).thenReturn(false, true);
        assertThrows(AuthProblem.class, () -> run("enable"));
        assertTrue(module.enabled());
        assertFalse(module.running());
        when(process.freePort()).thenThrow(new java.net.BindException());
        assertThrows(AuthProblem.class, () -> run("enable"));
        assertTrue(module.enabled());
    }

    @Test void corruptStateKeepsRecoveryAvailable() throws Exception {
        Files.writeString(Files.createDirectories(root.resolve("modules/auth")).resolve("state.json"), "{");
        module.reconcile();
        assertTrue(module.enabled());
        assertFalse(module.running());
        var api = new AuthModuleAdminController(module, new DeploySecurity(paths, "deploy-test", "127.0.0.1/32"));
        var req = new MockHttpServletRequest();
        req.addHeader(DeploySecurity.HEADER, "deploy-test");
        req.setRemoteAddr("192.0.2.1");
        assertThrows(SecurityException.class, () -> api.action("disable",null,req));
        req.setRemoteAddr("127.0.0.1");
        api.action("disable",null,req);
        assertFalse(module.enabled());
    }

    @Test void suppliedPathVerifiesMovesDeletesAndInstalls() throws Exception {
        Path incoming = Files.createDirectories(root.resolve("incoming"));
        byte[] archiveBytes = tarGz(archiveEntries(manifest(content)));
        Path source = incoming.resolve("moeshelf-auth.tar.gz");
        Files.write(source, archiveBytes);
        Path archive = root.resolve("lib/auth/moeshelf-auth-test.tar.gz");
        clearInvocations(releases);

        run("install", "path", source.toString(), false);
        assertArrayEquals(content, Files.readAllBytes(root.resolve("modules/auth/auth.jar")));
        assertArrayEquals(archiveBytes, Files.readAllBytes(archive));
        assertFalse(Files.exists(source));
        assertEquals(archive.toString(), module.info(true).get("packagePath"));
        assertEquals(true, module.info(true).get("offlinePackage"));
        verifyNoInteractions(releases);

        run("uninstall");
        run("install", "path", archive.toString(), false);
        assertArrayEquals(content, Files.readAllBytes(root.resolve("modules/auth/auth.jar")));
        assertTrue(Files.isRegularFile(archive));
        verifyNoInteractions(releases);
    }

    @Test void suppliedPathRejectsInvalidInputAndKeepsSource() throws Exception {
        Path incoming = Files.createDirectories(root.resolve("incoming"));
        assertEquals(400, assertThrows(AuthProblem.class,
                () -> run("install", "path", incoming.resolve("missing.tar.gz").toString(), false)).status);
        assertEquals(400, assertThrows(AuthProblem.class,
                () -> run("install", "path", "relative.tar.gz", false)).status);
        assertEquals(400, assertThrows(AuthProblem.class,
                () -> run("install", "path", null, false)).status);
        assertEquals(400, assertThrows(AuthProblem.class,
                () -> run("install", "unknown", null, false)).status);
        assertEquals(400, assertThrows(AuthProblem.class,
                () -> run("install", "remote", incoming.toString(), false)).status);
        Path txt = incoming.resolve("package.txt");
        Files.writeString(txt, "x");
        assertEquals(400, assertThrows(AuthProblem.class,
                () -> run("install", "path", txt.toString(), false)).status);

        Path broken = incoming.resolve("broken.tar.gz");
        Files.write(broken, new byte[]{1, 2, 3});
        assertEquals(409, assertThrows(AuthProblem.class,
                () -> run("install", "path", broken.toString(), false)).status);
        Path extra = incoming.resolve("extra.tar.gz");
        var extraEntries = archiveEntries(manifest(content));
        extraEntries.put("test/extra.txt", new byte[]{1});
        Files.write(extra, tarGz(extraEntries));
        assertEquals(409, assertThrows(AuthProblem.class,
                () -> run("install", "path", extra.toString(), false)).status);
        Path wrongHash = incoming.resolve("wrong.tar.gz");
        Files.write(wrongHash, tarGz(archiveEntries(manifest(content).replaceFirst("[0-9a-f]{64}", "0".repeat(64)))));
        assertEquals(409, assertThrows(AuthProblem.class,
                () -> run("install", "path", wrongHash.toString(), false)).status);
        Map<String, byte[]> missingManifest = new LinkedHashMap<>();
        missingManifest.put("test/moeshelf-auth-test.jar", content);
        Path missing = incoming.resolve("missing-manifest.tar.gz");
        Files.write(missing, tarGz(missingManifest));
        assertEquals(409, assertThrows(AuthProblem.class,
                () -> run("install", "path", missing.toString(), false)).status);

        assertTrue(Files.isRegularFile(broken));
        assertFalse(Files.exists(root.resolve("lib/auth/moeshelf-auth-test.tar.gz")));
        assertEquals("NOT_INSTALLED", module.status());
        try (var files = Files.list(root.resolve("modules/auth"))) { assertEquals(0, files.count()); }
        verifyNoInteractions(releases);
    }

    @Test void localDesignatedArchiveDoesNotFallBackToRemote() throws Exception {
        Path archive = Files.createDirectories(root.resolve("lib/auth")).resolve("moeshelf-auth-test.tar.gz");
        Files.write(archive, new byte[]{1, 2, 3});
        clearInvocations(releases);

        assertEquals(409, assertThrows(AuthProblem.class, () -> run("install")).status);
        verifyNoInteractions(releases);
        assertEquals("NOT_INSTALLED", module.status());

        run("install", "remote", null, false);
        assertArrayEquals(content, Files.readAllBytes(root.resolve("modules/auth/auth.jar")));
        verify(releases).moduleAssets("vtest", "moeshelf-auth-test.jar");
    }

    @Test void overwriteInstallRestartsEnabledModuleAndRejectsImplicitReplace() throws Exception {
        run("install");
        assertEquals(409, assertThrows(AuthProblem.class, () -> run("install")).status);
        assertEquals("INSTALLED", module.status());
        run("enable");
        assertTrue(module.running());

        run("install", "remote", null, true);
        assertTrue(module.enabled());
        assertTrue(module.running());
        assertEquals("ENABLED", module.status());
        verify(process, times(2)).start(any(), any(), any(), any());

        run("disable");
        run("install", "remote", null, true);
        assertFalse(module.enabled());
        assertFalse(module.running());
        assertEquals("INSTALLED", module.status());
        verify(process, times(2)).start(any(), any(), any(), any());
    }

    @Test void refreshReloadsStateAndProbesEnabledModule() throws Exception {
        run("install");
        run("enable");
        assertTrue(module.running());
        module.close();
        module = create(OsKind.LINUX);
        assertFalse(module.enabled());
        assertFalse(module.running());

        run("refresh");
        assertTrue(module.enabled());
        assertTrue(module.running());
        assertEquals(true, module.info(true).get("installed"));

        run("uninstall");
        assertFalse(module.enabled());
        run("refresh");
        assertEquals("NOT_INSTALLED", module.status());
        assertEquals(false, module.info(true).get("installed"));
    }

    @Test void refreshKeepsFailClosedWithoutStateWhenAuthWasEnabled() throws Exception {
        when(settings.all()).thenReturn(Map.of(SettingsService.KEY_AUTH_ENABLED, "true"));
        run("refresh");
        assertTrue(module.enabled());
        assertFalse(module.running());
    }

    @Test void windows() {
        module = create(OsKind.WINDOWS);
        assertThrows(AuthProblem.class, () -> run("install"));
        assertFalse(module.enabled());
    }
}
