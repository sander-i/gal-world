/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 sander
 */

package io.github.sander_i.web;

import io.github.sander_i.domain.Game;
import io.github.sander_i.repo.GameRepository;
import io.github.sander_i.service.SessionService;
import io.github.sander_i.service.ViewLeaseService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 移动端「运行中」列表（MOBILE-PLAN §5.1）。
 *
 * <p>手机端首屏只关心「现在有哪些游戏在跑」，而 /api/games 会同步磁盘、查标签/公司/
 * 媒体、算时长，字段多到几十个。这里只返回列表页需要的 7 个字段，且只查一次批量状态，
 * 让移动网络下的轮询成本可控。
 *
 * <p>没有运行中的游戏时返回空数组而不是 404：这是「当前集合为空」的语义，
 * 前端不该把空列表当成接口不存在。
 */
@RestController
@RequestMapping("/api/sessions")
public class RunningSessionsController {

    /**
     * @param cover 封面访问地址，与 {@link GameView#coverPath()} 同源：
     *              media 上传时写成 {@code /media/<id>/<file>?v=<内容摘要>}，
     *              已带版本参数，可直接长缓存
     */
    public record RunningSessionView(String id, String name, String iconPath, String cover,
                                     String state, boolean streamReady, boolean viewing) {
    }

    private final GameRepository games;
    private final SessionService sessions;
    private final SessionController sessionView;
    /** 可为 null：单测不装配租约服务时按「没人看」处理 */
    private final ViewLeaseService leases;

    public RunningSessionsController(GameRepository games, SessionService sessions,
                                     SessionController sessionView) {
        this(games, sessions, sessionView, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public RunningSessionsController(GameRepository games, SessionService sessions,
                                     SessionController sessionView, ViewLeaseService leases) {
        this.games = games;
        this.sessions = sessions;
        this.sessionView = sessionView;
        this.leases = leases;
    }

    @GetMapping("/running")
    public List<RunningSessionView> running() {
        List<Game> all = games.findAllByOrderByNameAsc();
        if (all.isEmpty()) {
            return List.of();
        }
        // 一次批量状态：Linux 上只 fork 一次 systemctl list-units，
        // 不要在这里按游戏逐个查，否则运行中的游戏越多越慢。
        Map<String, SessionService.SessionStatus> states = sessions.statuses(all);
        List<RunningSessionView> out = new ArrayList<>();
        for (Game g : all) {
            SessionService.SessionStatus st = states.get(g.getId());
            if (st == null || st.state() != SessionService.State.RUNNING) {
                continue;
            }
            out.add(new RunningSessionView(
                    g.getId(),
                    g.getName(),
                    g.getIconPath(),
                    g.getCoverPath(),
                    st.state().name(),
                    sessionView.streamReady(g, st),
                    leases != null && leases.viewing(g.getId())));
        }
        return out;
    }
}
