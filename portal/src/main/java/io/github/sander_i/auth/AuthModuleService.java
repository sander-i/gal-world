// SPDX-License-Identifier: MIT
package io.github.sander_i.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.sander_i.config.PathConfig;
import io.github.sander_i.i18n.I18n;
import io.github.sander_i.platform.ArtifactDownloader;
import io.github.sander_i.platform.OsKind;
import io.github.sander_i.service.SettingsService;
import io.github.sander_i.update.ReleaseClient;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static io.github.sander_i.auth.AuthModuleState.Status.*;

@Service
public class AuthModuleService {
    private static final Logger log = LoggerFactory.getLogger(AuthModuleService.class);
    private final Path root, directory, jar, data, output;
    private final SettingsService settings;
    private final ObjectMapper json;
    private final ReleaseClient releases;
    private final ArtifactDownloader downloader;
    private final AuthProcess process;
    private final String version;
    private final boolean supported;
    private final long startupNanos;
    private final AtomicBoolean busy = new AtomicBoolean();
    private final List<String> lines = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService monitor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "auth-monitor");
        t.setDaemon(true);
        return t;
    });
    private ScheduledFuture<?> polling;
    private volatile AuthModuleState state = AuthModuleState.EMPTY;
    private volatile boolean needsBootstrap;
    private volatile long checkedAt;
    private volatile Set<String> sessions = Set.of();

    @Autowired
    AuthModuleService(PathConfig paths, SettingsService settings, ObjectMapper json, ReleaseClient releases,
                      ArtifactDownloader downloader, AuthProcess process, @Value("${moeshelf.version}") String version) {
        this(paths, settings, json, releases, downloader, process, version, OsKind.current(), Duration.ofSeconds(30));
    }

    AuthModuleService(PathConfig paths, SettingsService settings, ObjectMapper json, ReleaseClient releases,
                      ArtifactDownloader downloader, AuthProcess process, String version, OsKind os, Duration timeout) {
        this.settings = settings;
        this.json = json;
        this.releases = releases;
        this.downloader = downloader;
        this.process = process;
        this.version = version;
        this.supported = os == OsKind.LINUX;
        startupNanos = timeout.toNanos();
        root = paths.root();
        directory = paths.root().resolve("modules/auth");
        jar = directory.resolve("auth.jar");
        data = paths.dataDir().resolve("auth");
        output = paths.logsDir().resolve("auth-module.log");
    }

    @PostConstruct
    void reconcile() {
        if (!supported) return;
        Path file = directory.resolve("state.json");
        try {
            if (Files.notExists(file)) {
                if ("true".equals(settings.all().get(SettingsService.KEY_AUTH_ENABLED))) failClosed();
                return;
            }
            AuthModuleState.permissions(file, "rw-------");
            state = json.readValue(file.toFile(), AuthModuleState.class);
            Objects.requireNonNull(state.status());
            settings.update(Map.of(SettingsService.KEY_AUTH_ENABLED, Boolean.toString(enabled())));
            if (!Files.isRegularFile(jar)) {
                // A lost installation file is not authorization to turn off sign-in.
                log.warn("登录模块 jar 缺失，请重新安装");
                return;
            }
            if (enabled()) {
                String language = settings.get(SettingsService.KEY_LANGUAGE);
                busy.set(true);
                monitor.schedule(() -> I18n.runAs(language, () -> {
                    try { enable(); }
                    catch (Exception e) { failed(); }
                    finally { busy.set(false); }
                }), 1, TimeUnit.SECONDS);
            }
        } catch (Exception e) {
            failClosed();
        }
    }

    private void failClosed() {
        state = new AuthModuleState(ENABLED, version, 0, "", "");
        log.error("登录模块状态无法读取，已拒绝受保护请求");
    }

    public boolean enabled() { return state.status() == ENABLED; }
    public String status() { return state.status().name(); }
    boolean running() {
        long last = checkedAt;
        return enabled() && last != 0 && System.nanoTime() - last < TimeUnit.SECONDS.toNanos(30) && process.alive();
    }
    boolean active(String sid) { return running() && sessions.contains(sid); }
    String signingSecret() { return state.signingSecret(); }

    Map<String, Object> info(boolean admin) {
        var out = new LinkedHashMap<String, Object>();
        out.put("status", status());
        out.put("supported", supported);
        out.put("installed", state.status() != NOT_INSTALLED && Files.isRegularFile(jar));
        out.put("enabled", enabled());
        out.put("enforcing", enabled());
        out.put("running", running());
        out.put("needsBootstrap", running() && needsBootstrap);
        if (admin) {
            out.put("version", state.version());
            new AuthModulePackages(root, version, json, releases, downloader).describe(out);
            out.put("port", state.port());
            out.put("dataDir", data.toString());
            out.put("busy", busy.get());
            out.put("logs", List.copyOf(lines));
        }
        return out;
    }

    void operate(String action, boolean purge, String ip) {
        operate(action, purge, ip, null, null, false);
    }

    void operate(String action, boolean purge, String ip, String source, String packagePath, boolean overwrite) {
        if (!supported) throw new AuthProblem(409, I18n.t("暂不支持，Linux 先行"));
        if (!busy.compareAndSet(false, true)) throw new AuthProblem(409, I18n.t("登录模块操作进行中"));
        lines.clear();
        log.info("auth action={} purge={} remote={}", action, purge, ip);
        try {
            switch (action) {
                case "install" -> install(source, packagePath, overwrite);
                case "enable" -> enable();
                case "disable" -> disable();
                case "uninstall" -> {
                    disable();
                    deleteTree(directory);
                    state = AuthModuleState.EMPTY;
                    if (purge) deleteTree(data);
                }
                case "refresh" -> reconcileStatus();
                default -> throw new AuthProblem(400, I18n.t("未知操作"));
            }
            lines.add(I18n.t("操作完成"));
        } catch (AuthProblem e) {
            lines.add(e.getMessage());
            throw e;
        } catch (Exception e) {
            failed();
            throw AuthProblem.unavailable();
        } finally {
            busy.set(false);
        }
    }

    private synchronized void reconcileStatus() {
        Path file = directory.resolve("state.json");
        try {
            if (Files.notExists(file)) {
                if ("true".equals(settings.all().get(SettingsService.KEY_AUTH_ENABLED))) failClosed();
                else state = AuthModuleState.EMPTY;
                needsBootstrap = false;
                checkedAt = 0;
                sessions = Set.of();
                return;
            }
            AuthModuleState.permissions(file, "rw-------");
            state = json.readValue(file.toFile(), AuthModuleState.class);
            Objects.requireNonNull(state.status());
            settings.update(Map.of(SettingsService.KEY_AUTH_ENABLED, Boolean.toString(enabled())));
        } catch (Exception e) {
            failClosed();
            return;
        }
        if (Files.notExists(jar)) {
            checkedAt = 0;
            sessions = Set.of();
        } else if (enabled()) {
            probe();
        }
    }

    private void failed() {
        lines.add(I18n.t("操作失败，请检查发布源、目录权限和 auth-module.log"));
        log.warn("登录模块操作失败，详见 {}", output);
    }

    private void save(AuthModuleState next) throws IOException {
        next.save(directory, json);
        state = next;
    }

    private void install(String source, String packagePath, boolean overwrite) throws Exception {
        boolean wasRunning = running();
        boolean wasEnabled = enabled();
        if (!overwrite && state.status() != NOT_INSTALLED && Files.isRegularFile(jar))
            throw new AuthProblem(409, I18n.t("登录模块已安装，如需替换请启用覆盖安装"));
        Files.createDirectories(directory);
        Path part = Files.createTempFile(directory, "auth-", ".part");
        try {
            new AuthModulePackages(root, version, json, releases, downloader)
                    .install(source, packagePath, part, lines::add);
            if (overwrite && wasRunning) disable();
            AuthModuleState.permissions(part, "rw-r--r--");
            Files.move(part, jar, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            save(new AuthModuleState(wasEnabled ? ENABLED : INSTALLED, version, 0, "", ""));
            if (overwrite && wasEnabled) enable();
        } finally {
            Files.deleteIfExists(part);
        }
    }

    private synchronized void enable() throws Exception {
        if (running()) return;
        if (!Files.isRegularFile(jar) || state.status() == NOT_INSTALLED)
            throw new AuthProblem(409, I18n.t("请先安装登录模块"));
        stop(false);
        lines.add(I18n.t("正在启动登录模块"));
        save(state.start(0));
        settings.update(Map.of(SettingsService.KEY_AUTH_ENABLED, "true"));
        save(state.start(process.freePort()));
        process.start(state, jar, data, output);
        long deadline = System.nanoTime() + startupNanos;
        while (process.alive() && System.nanoTime() < deadline) {
            if (probe()) {
                polling = monitor.scheduleWithFixedDelay(this::probe, 10, 10, TimeUnit.SECONDS);
                lines.add(I18n.t("登录模块已就绪"));
                return;
            }
            Thread.sleep(200);
        }
        stop(false);
        throw new AuthProblem(503, I18n.t("启动失败或探活超时，请检查 auth-module.log"));
    }

    private synchronized void disable() throws Exception {
        lines.add(I18n.t("正在停止登录模块"));
        stop(true);
        if (state.status() != NOT_INSTALLED && state.status() != DISABLED) save(state.disable());
        settings.update(Map.of(SettingsService.KEY_AUTH_ENABLED, "false"));
    }

    private void stop(boolean revoke) throws IOException, InterruptedException {
        if (polling != null) polling.cancel(false);
        checkedAt = 0;
        sessions = Set.of();
        process.stop(state, revoke);
    }

    private synchronized boolean probe() {
        if (!enabled() || !process.alive()) return false;
        try {
            var health = process.call(state, "GET", "health", null, null);
            if (!health.path("ok").asBoolean() || !state.version().equals(health.path("version").asText())) {
                checkedAt = 0;
                return false;
            }
            needsBootstrap = health.path("needsBootstrap").asBoolean();
            syncSessions();
            return true;
        } catch (RuntimeException e) {
            checkedAt = 0;
            return false;
        }
    }

    private void syncSessions() {
        long start = System.nanoTime();
        var active = process.call(state, "GET", "sessions", null, null);
        if (!active.isArray()) throw AuthProblem.unavailable();
        var ids = new HashSet<String>();
        active.forEach(id -> ids.add(id.asText()));
        sessions = Set.copyOf(ids);
        checkedAt = start;
    }

    // Serialize session mutations with snapshots so an older snapshot never re-enables a revoked sid.
    synchronized JsonNode request(String method, String path, Object body, String actor) {
        if (!running()) throw AuthProblem.unavailable();
        try {
            var result = process.call(state, method, path, body, actor);
            if ("bootstrap".equals(path)) needsBootstrap = false;
            return result;
        } finally {
            if (!"GET".equals(method)) {
                try { syncSessions(); }
                catch (RuntimeException e) { checkedAt = 0; throw AuthProblem.unavailable(); }
            }
        }
    }

    private void deleteTree(Path root) throws IOException {
        if (Files.notExists(root, LinkOption.NOFOLLOW_LINKS)) return;
        try (var files = Files.walk(root)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
        }
    }

    @PreDestroy
    synchronized void close() throws Exception {
        monitor.shutdownNow();
        stop(false);
    }
}
