/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 sander
 */

package io.github.sander_i.service;

import io.github.sander_i.auth.CurrentUser;
import io.github.sander_i.config.PathConfig;
import io.github.sander_i.i18n.I18n;
import io.github.sander_i.platform.CommandRunner;
import io.github.sander_i.platform.OsKind;
import io.github.sander_i.platform.RuntimeMode;
import io.github.sander_i.repo.GameRepository;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 会话管理门面：按当前操作系统选择后端实现，对外 API 保持不变。
 *
 * Linux 宿主机 → {@link SystemdSessionManager}（systemctl --user）
 * Linux 容器 → {@link LinuxProcessSessionManager}（子进程 + pid 文件）
 * Windows → {@link WindowsProcessSessionManager}（子进程 + pid 文件）
 */
@Service
public class SessionService {

    public enum State { RUNNING, BUSY, STOPPED, FAILED, UNKNOWN, UNSUPPORTED }

    public static class Conflict extends RuntimeException {
        public Conflict() { super(I18n.t("其他账号正在游玩，请等待游戏关闭")); }
    }

    public static class SaveFailure extends RuntimeException {
        SaveFailure(Exception cause) { super(I18n.t("无法切换游戏存档，操作已中止"), cause); }
    }

    /**
     * @param crashed 上次是我们启动的，但现在不是 active —— 说明游戏自己退出了
     *                （崩溃、游戏关闭、被系统杀掉），可以一键重启
     */
    public record SessionStatus(String gameId, State state, String raw, String streamUrl,
                                boolean crashed) {
    }

    private final SessionManager delegate;
    /** 停会话时顺手清观看租约；测试与无租约场景可为 null */
    private final ViewLeaseService leases;
    private final SaveService saves;

    public SessionService(PathConfig paths, GameRepository games, CommandRunner runner,
                          @Value("${moeshelf.stream-url:}") String streamUrl) {
        this(paths, games, runner, streamUrl, null, new SaveService(paths, games));
    }

    @org.springframework.beans.factory.annotation.Autowired
    public SessionService(PathConfig paths, GameRepository games, CommandRunner runner,
                          @Value("${moeshelf.stream-url:}") String streamUrl,
                          ViewLeaseService leases, SaveService saves) {
        this(createDelegate(paths, games, runner, streamUrl), leases, saves);
    }

    private static SessionManager createDelegate(PathConfig paths, GameRepository games,
                                                  CommandRunner runner, String streamUrl) {
        if (OsKind.current() == OsKind.WINDOWS) {
            return new WindowsProcessSessionManager(paths, games, runner, streamUrl);
        }
        if (OsKind.current() == OsKind.LINUX && RuntimeMode.current() == RuntimeMode.CONTAINER) {
            return new LinuxProcessSessionManager(paths, games, runner, streamUrl);
        }
        return new SystemdSessionManager(paths, runner, streamUrl);
    }

    SessionService(SessionManager delegate, ViewLeaseService leases, SaveService saves) {
        this.delegate = delegate;
        this.leases = leases;
        this.saves = saves;
    }

    @PostConstruct
    void logBackend() {
        org.slf4j.LoggerFactory.getLogger(SessionService.class)
                .info("会话后端: {}", delegate.getClass().getSimpleName());
    }

    public String unitName(String gameId) {
        if (delegate instanceof SystemdSessionManager s) {
            return s.unitName(gameId);
        }
        java.nio.file.Path dir = java.nio.file.Path.of(System.getProperty("user.home"),
                ".config", "systemd", "user");
        boolean hasNew = java.nio.file.Files.exists(dir.resolve("moeshelf-game@.service"));
        boolean hasOld = java.nio.file.Files.exists(dir.resolve("galworld-game@.service"));
        return (!hasNew && hasOld ? "galworld-game@" : "moeshelf-game@") + gameId + ".service";
    }

    public SessionStatus status(String gameId, int port) {
        return visible(delegate.status(gameId, port));
    }

    public String owner(String gameId) {
        return saves.owner(gameId);
    }

    /** 游戏自行关闭时没有 stop 请求。再次核实状态后归档，防止列表缓存过期误收运行中的存档。 */
    void parkIfStopped(String gameId, int port) {
        synchronized (SaveService.gameLock(gameId)) {
            if (!saves.owns(gameId, null) && stopped(freshStatus(gameId, port))) {
                if (leases != null) leases.release(gameId);
                activate(gameId, null);
            }
        }
    }

    private SessionStatus visible(SessionStatus status) {
        if (status.state() == State.RUNNING && CurrentUser.isRequest()
                && !saves.owns(status.gameId(), CurrentUser.accountId())) {
            return new SessionStatus(status.gameId(), State.BUSY, "busy", null, false);
        }
        return status;
    }

    /** 在存档切换前绕过列表缓存，避免并发轮询把过期的 inactive 写回缓存。 */
    public SessionStatus freshStatus(String gameId, int port) {
        return visible(delegate instanceof SystemdSessionManager systemd
                ? systemd.freshStatus(gameId, port) : delegate.status(gameId, port));
    }

    public static boolean stopped(SessionStatus status) {
        return status.state() == State.STOPPED || status.state() == State.FAILED;
    }

    /** 批量状态：列表页用，Linux 上一次 systemctl 拿全部单元 */
    public java.util.Map<String, SessionStatus> statuses(java.util.List<io.github.sander_i.domain.Game> games) {
        var states = new java.util.HashMap<>(delegate.statuses(games));
        states.replaceAll((id, status) -> visible(status));
        return states;
    }

    public SessionStatus start(String gameId, int port) {
        synchronized (SaveService.gameLock(gameId)) {
            var before = freshStatus(gameId, port);
            if (before.state() == State.BUSY) throw new Conflict();
            if (!stopped(before)) return before;
            String user = CurrentUser.accountId();
            if (!saves.owns(gameId, user) && leases != null) leases.release(gameId);
            activate(gameId, user);
            return delegate.start(gameId, port);
        }
    }

    private void activate(String gameId, String user) {
        try {
            saves.activate(gameId, user);
        } catch (java.io.IOException | IllegalStateException e) {
            org.slf4j.LoggerFactory.getLogger(SessionService.class).error("存档切换失败 {}", gameId, e);
            throw new SaveFailure(e);
        }
    }

    public SessionStatus stop(String gameId, int port) {
        synchronized (SaveService.gameLock(gameId)) {
            if (CurrentUser.isRequest() && !saves.owns(gameId, CurrentUser.accountId())
                    && !stopped(freshStatus(gameId, port))) throw new Conflict();
            SessionStatus st = delegate.stop(gameId, port);
            if (leases != null) leases.release(gameId);
            if (stopped(st) && stopped(freshStatus(gameId, port))) activate(gameId, null);
            return st;
        }
    }

    /** 当前会话的启动时间；没在运行返回 null。空闲判定用它做兜底基准。 */
    public java.time.Instant startedAt(String gameId) {
        return delegate.startedAt(gameId);
    }
}
