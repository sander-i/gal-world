// SPDX-License-Identifier: MIT
package io.github.sander_i.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.sander_i.i18n.I18n;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

@Component
class AuthProcess {
    private final ObjectMapper json;
    private final HttpClient client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
            .connectTimeout(Duration.ofSeconds(1)).build();
    private volatile Process child;

    AuthProcess(ObjectMapper json) { this.json = json; }

    int freePort() throws IOException {
        try (var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return socket.getLocalPort();
        }
    }

    void start(AuthModuleState state, Path jar, Path data, Path log) throws IOException {
        Files.createDirectories(data);
        AuthModuleState.permissions(data, "rwx------");
        Files.createDirectories(log.getParent());
        if (Files.notExists(log)) Files.createFile(log);
        AuthModuleState.permissions(log, "rw-r-----");
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-jar", jar.toString(), "--server.address=127.0.0.1", "--server.port=" + state.port(),
                "--moeshelf.auth.data=" + data, "--galworld.auth.data=" + data,
                "--spring.config.location=classpath:/application.yml");
        builder.directory(jar.getParent().toFile());
        // Never expose the signing key in argv or pass Portal deployment credentials to the module.
        var env = builder.environment();
        env.clear();
        env.put("MOESHELF_AUTH_TOKEN", state.moduleToken());
        env.put("MOESHELF_AUTH_SIGNING", state.signingSecret());
        env.put("GALWORLD_AUTH_TOKEN", state.moduleToken());
        env.put("GALWORLD_AUTH_SIGNING", state.signingSecret());
        child = builder.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile())).start();
    }

    boolean alive() { return child != null && child.isAlive(); }

    JsonNode call(AuthModuleState state, String method, String path, Object body, String actor) {
        if (!alive()) throw AuthProblem.unavailable();
        try {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + state.port() + "/internal/" + path))
                    .timeout(Duration.ofSeconds(method.equals("GET") ? 2 : 5))
                    .header("X-MoeShelf-Module-Token", state.moduleToken())
                    .header("X-GalWorld-Module-Token", state.moduleToken())
                    .header("Content-Type", "application/json");
            if (actor != null) {
                request.header("X-MoeShelf-Actor", actor);
                request.header("X-GalWorld-Actor", actor);
            }
            request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
            var response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
            var result = json.readTree(response.body());
            if (response.statusCode() >= 400) {
                throw AuthProblem.internal(response.statusCode(), result.path("code").asText());
            }
            return result;
        } catch (IOException e) {
            throw AuthProblem.unavailable();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw AuthProblem.unavailable();
        }
    }

    void stop(AuthModuleState state, boolean revoke) throws IOException, InterruptedException {
        if (!alive()) return;
        if (revoke) {
            try { call(state, "POST", "revoke-all", null, null); } catch (AuthProblem ignored) { /* rotate on disk */ }
        }
        try { call(state, "POST", "shutdown", null, null); } catch (AuthProblem ignored) { /* fallback below */ }
        if (!child.waitFor(5, TimeUnit.SECONDS)) child.destroy();
        if (!child.waitFor(2, TimeUnit.SECONDS)) child.destroyForcibly();
        if (!child.waitFor(2, TimeUnit.SECONDS)) throw new IOException(I18n.t("登录模块未能停止"));
    }
}
