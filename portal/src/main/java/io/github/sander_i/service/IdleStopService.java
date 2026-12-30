/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 sander
 */

package io.github.sander_i.service;

import io.github.sander_i.domain.Game;
import io.github.sander_i.repo.GameRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * 空闲自动停止。
 *
 * 判定依据是**最后一次心跳时间**：心跳只在游玩页可见时才有，
 * 所以「用户离开游玩页 / 关掉标签」都会让心跳停下，
 * 超过设定分钟数就自动停掉会话，省下 CPU 与编码资源。
 *
 * 关闭方式：设置里 idleStopMinutes = 0。
 */
@Service
public class IdleStopService {

    private static final Logger log = LoggerFactory.getLogger(IdleStopService.class);

    private final SettingsService settings;
    private final GameRepository games;
    private final PlaytimeService playtime;
    private final SessionService sessions;

    public IdleStopService(SettingsService settings, GameRepository games,
                           PlaytimeService playtime, SessionService sessions) {
        this.settings = settings;
        this.games = games;
        this.playtime = playtime;
        this.sessions = sessions;
    }

    /** 每 60 秒扫一次 */
    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    public void sweep() {
        List<Game> all = games.findAll();
        Instant now = Instant.now();
        for (Game g : all) {
            try {
                synchronized (SaveService.gameLock(g.getId())) {
                    check(g, now);
                }
            } catch (RuntimeException e) {
                log.warn("空闲检查失败 {}: {}", g.getId(), e.toString());
            }
        }
    }

    private void check(Game g, Instant now) {
        var st = sessions.status(g.getId(), g.getPort());
        if (st.state() != SessionService.State.RUNNING) {
            if (SessionService.stopped(st)) sessions.parkIfStopped(g.getId(), g.getPort());
            return;
        }
        String owner = sessions.owner(g.getId());
        int minutes = owner == null ? settings.idleStopMinutes() : settings.idleStopMinutes(owner);
        if (minutes <= 0) return;
        // 上个账号的游戏异常退出时可能仍有未结算的心跳，不能用它提前停止新会话。
        Instant last = playtime.lastBeat(g.getId());
        Instant started = sessions.startedAt(g.getId());
        if (last == null || (started != null && started.isAfter(last))) last = started;
        if (last == null) return;
        long idleMinutes = Duration.between(last, now).toMinutes();
        if (idleMinutes >= minutes) {
            log.info("空闲 {} 分钟，自动停止会话 {}（阈值 {} 分钟）",
                    idleMinutes, g.getId(), minutes);
            sessions.stop(g.getId(), g.getPort());
            playtime.closeOpen(g.getId());
        }
    }
}
