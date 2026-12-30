/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 sander
 */

package io.github.sander_i.service;

import io.github.sander_i.config.PathConfig;
import io.github.sander_i.domain.Game;
import io.github.sander_i.i18n.I18n;
import io.github.sander_i.platform.CommandRunner;
import io.github.sander_i.repo.GameRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Linux 容器会话后端：容器内没有 systemd，直接以子进程启动 run-game.sh。
 *
 * 与 {@link SystemdSessionManager} 的差异：
 * - 会话不经过 systemd，而是 Portal 启动的独立子进程（setsid 等价效果：Portal 退出不主动杀它）；
 * - 用 data/sessions/&lt;id&gt;.pid 记录 pid 与环境标记，Portal 重启后仍可识别会话；
 * - XDG_RUNTIME_DIR 固定到 ${root}/data/run，PulseAudio 也监听同一路径；
 * - 停止时先发 SIGTERM，让 run-game.sh 的 trap 清理 Xvfb/Wine，超时再强杀进程树。
 */
public class LinuxProcessSessionManager implements SessionManager {

    private static final Logger log = LoggerFactory.getLogger(LinuxProcessSessionManager.class);
    private static final Duration STOP_GRACE = Duration.ofSeconds(25);
    private static final String SESSION_ENV = "MOESHELF_SESSION_GAME";

    private final PathConfig paths;
    private final GameRepository games;
    private final CommandRunner runner;
    private final String streamBaseUrl;

    public LinuxProcessSessionManager(PathConfig paths, GameRepository games,
                                      CommandRunner runner, String streamBaseUrl) {
        this.paths = paths;
        this.games = games;
        this.runner = runner;
        this.streamBaseUrl = streamBaseUrl;
    }

    @Override
    public SessionService.SessionStatus status(String gameId, int port) {
        SessionRecord rec = readRecord(gameId).orElse(null);
        if (rec == null) {
            boolean stopped = Files.exists(stoppedMarker(gameId));
            return new SessionService.SessionStatus(gameId, SessionService.State.STOPPED,
                    stopped ? "stopped" : "not-started", null, false);
        }
        if (alive(rec)) {
            clear(stoppedMarker(gameId));
            return new SessionService.SessionStatus(gameId, SessionService.State.RUNNING,
                    "running", streamUrl(port), false);
        }
        boolean userStopped = Files.exists(stoppedMarker(gameId));
        return new SessionService.SessionStatus(gameId,
                userStopped ? SessionService.State.STOPPED : SessionService.State.FAILED,
                userStopped ? "stopped" : "exited", null, !userStopped);
    }

    @Override
    public SessionService.SessionStatus start(String gameId, int port) {
        SessionRecord existing = readRecord(gameId).orElse(null);
        if (existing != null && alive(existing)) {
            return status(gameId, port);
        }
        Game game = games.findById(gameId).orElse(null);
        if (game == null) {
            return new SessionService.SessionStatus(gameId, SessionService.State.UNKNOWN,
                    "game not found", null, false);
        }
        Path script = paths.root().resolve("bin/run-game.sh");
        if (!Files.isRegularFile(script)) {
            return new SessionService.SessionStatus(gameId, SessionService.State.FAILED,
                    I18n.t("运行时脚本不存在: {0}，请先完成一键安装", script), null, true);
        }
        clear(stoppedMarker(gameId));
        Path logFile = paths.logsDir().resolve(gameId + ".log");
        Path pidFile = recordFile(gameId);
        try {
            Files.createDirectories(logFile.getParent());
            Files.createDirectories(pidFile.getParent());
            Files.createDirectories(paths.dataDir().resolve("run"));
            Files.createDirectories(gameWorkDir(game));
            appendLog(logFile, "[start] game=" + gameId + " script=" + script);

            ProcessBuilder pb = new ProcessBuilder("bash", script.toString(), gameId);
            pb.directory(gameWorkDir(game).toFile());
            pb.environment().put("MOESHELF_ROOT", paths.root().toString());
            pb.environment().put("XDG_RUNTIME_DIR", runDir().toString());
            pb.environment().put(SESSION_ENV, gameId);
            pb.redirectErrorStream(true);
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile.toFile()));
            Process p = pb.start();
            writeRecord(pidFile, new SessionRecord(gameId, p.pid(), script.toString(),
                    System.currentTimeMillis(), pidFile));
            return status(gameId, port);
        } catch (IOException e) {
            log.warn("启动容器内游戏会话失败 {}: {}", gameId, e.toString());
            appendLog(logFile, "[error] " + e);
            return new SessionService.SessionStatus(gameId, SessionService.State.FAILED,
                    e.getMessage(), null, true);
        }
    }

    @Override
    public SessionService.SessionStatus stop(String gameId, int port) {
        SessionRecord rec = readRecord(gameId).orElse(null);
        if (rec != null && alive(rec)) {
            Optional<ProcessHandle> handle = ProcessHandle.of(rec.pid());
            if (handle.isPresent()) {
                ProcessHandle h = handle.get();
                List<ProcessHandle> children = new ArrayList<>();
                h.descendants().forEach(children::add);
                // SIGTERM 先给 run-game.sh，让它的 trap 清掉 Xvfb / Wine / 临时文件
                h.destroy();
                long deadline = System.nanoTime() + STOP_GRACE.toNanos();
                while (h.isAlive() && System.nanoTime() < deadline) {
                    try {
                        Thread.sleep(200);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                if (h.isAlive()) {
                    log.warn("容器会话 {} 未在 {}s 内退出，强制结束进程树", gameId, STOP_GRACE.toSeconds());
                    for (ProcessHandle c : children) {
                        c.destroyForcibly();
                    }
                    h.destroyForcibly();
                }
            }
            if (alive(rec) || ProcessHandle.of(rec.pid()).map(ProcessHandle::isAlive).orElse(false)) {
                return status(gameId, port);
            }
        }
        clear(rec == null ? recordFile(gameId) : rec.pidFile());
        write(stoppedMarker(gameId));
        appendLog(paths.logsDir().resolve(gameId + ".log"), "[stop] game=" + gameId);
        return status(gameId, port);
    }

    @Override
    public java.time.Instant startedAt(String gameId) {
        SessionRecord rec = readRecord(gameId).orElse(null);
        if (rec == null || !alive(rec) || rec.startedAt() <= 0) {
            return null;
        }
        return java.time.Instant.ofEpochMilli(rec.startedAt());
    }

    private record SessionRecord(String gameId, long pid, String command, long startedAt, Path pidFile) {
    }

    private Path runDir() {
        return paths.dataDir().resolve("run");
    }

    private Path recordFile(String gameId) {
        return paths.dataDir().resolve("sessions").resolve(gameId + ".pid");
    }

    private Path stoppedMarker(String gameId) {
        return paths.dataDir().resolve("session-intent").resolve(gameId + ".stopped");
    }

    private void writeRecord(Path file, SessionRecord rec) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("pid=").append(rec.pid()).append('\n');
        sb.append("command=").append(rec.command()).append('\n');
        sb.append("startedAt=").append(rec.startedAt()).append('\n');
        Files.writeString(file, sb.toString(), StandardCharsets.UTF_8);
    }

    private Optional<SessionRecord> readRecord(String gameId) {
        Path file = recordFile(gameId);
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            long pid = -1;
            String command = "";
            long started = 0;
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                int eq = line.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String k = line.substring(0, eq);
                String v = line.substring(eq + 1).strip();
                switch (k) {
                    case "pid" -> pid = Long.parseLong(v);
                    case "command" -> command = v;
                    case "startedAt" -> started = Long.parseLong(v);
                    default -> { }
                }
            }
            if (pid <= 0) {
                return Optional.empty();
            }
            return Optional.of(new SessionRecord(gameId, pid, command, started, file));
        } catch (IOException | NumberFormatException e) {
            log.debug("读取会话记录失败 {}: {}", file, e.toString());
            return Optional.empty();
        }
    }

    /**
     * 进程存活且仍是当初启动的会话。
     *
     * pid 会被系统复用，所以优先读 /proc/&lt;pid&gt;/environ 里的 MOESHELF_SESSION_GAME 标记；
     * 该标记在 run-game.sh exec 成 selkies 后依然保留。读不到时退回只判存活。
     */
    private boolean alive(SessionRecord rec) {
        Optional<ProcessHandle> handle = ProcessHandle.of(rec.pid());
        if (handle.isEmpty() || !handle.get().isAlive()) {
            return false;
        }
        String marker = SESSION_ENV + "=" + rec.gameId();
        try {
            byte[] env = Files.readAllBytes(Path.of("/proc/" + rec.pid() + "/environ"));
            String raw = new String(env, StandardCharsets.UTF_8);
            for (String entry : raw.split("\0")) {
                if (entry.equals(marker)) {
                    return true;
                }
            }
            return false;
        } catch (IOException e) {
            // 非 Linux 或权限不足时无法读 environ，退化为只判存活
            return true;
        }
    }

    private Path gameWorkDir(Game game) {
        String workDir = game.getWorkDir();
        return workDir == null || workDir.isBlank()
                ? paths.gameDir(game.getId()) : Path.of(workDir);
    }

    private void write(Path p) {
        try {
            Files.createDirectories(p.getParent());
            Files.writeString(p, String.valueOf(System.currentTimeMillis()));
        } catch (IOException e) {
            log.warn("写会话标记失败 {}: {}", p, e.toString());
        }
    }

    private void clear(Path p) {
        try {
            Files.deleteIfExists(p);
        } catch (IOException e) {
            log.warn("清会话标记失败 {}: {}", p, e.toString());
        }
    }

    private void appendLog(Path logFile, String line) {
        try {
            Files.createDirectories(logFile.getParent());
            Files.writeString(logFile, line + System.lineSeparator(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            log.debug("写会话日志失败 {}: {}", logFile, e.toString());
        }
    }

    private String streamUrl(int port) {
        if (streamBaseUrl == null || streamBaseUrl.isBlank()) {
            return null;
        }
        if (streamBaseUrl.contains("?") || streamBaseUrl.endsWith("/")) {
            return streamBaseUrl;
        }
        return streamBaseUrl + "/";
    }
}
