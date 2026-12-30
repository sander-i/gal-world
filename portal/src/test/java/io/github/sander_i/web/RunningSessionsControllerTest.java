/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 sander
 */

package io.github.sander_i.web;

import io.github.sander_i.domain.Game;
import io.github.sander_i.repo.GameRepository;
import io.github.sander_i.service.SessionService;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class RunningSessionsControllerTest {

    private Game game(String id) {
        Game g = new Game();
        g.setId(id);
        g.setName(id.toUpperCase());
        g.setIconPath("/media/" + id + "/icon.png?v=abc");
        g.setCoverPath("/media/" + id + "/cover-1.png?v=def");
        return g;
    }

    /** streamReady 由 SessionController 的共享判定提供，这里直接给固定结果 */
    private SessionController sessionView(boolean ready) {
        SessionController c = mock(SessionController.class);
        when(c.streamReady(any(), any())).thenReturn(ready);
        return c;
    }

    @Test
    void returnsOnlyRunningGamesWithStreamReadiness() {
        GameRepository repo = mock(GameRepository.class);
        SessionService sessions = mock(SessionService.class);
        when(repo.findAllByOrderByNameAsc()).thenReturn(List.of(game("a"), game("b")));
        when(sessions.statuses(anyList())).thenReturn(Map.of(
                "a", new SessionService.SessionStatus("a", SessionService.State.RUNNING,
                        "active", null, false),
                "b", new SessionService.SessionStatus("b", SessionService.State.STOPPED,
                        "inactive", null, false)));

        var controller = new RunningSessionsController(repo, sessions, sessionView(true));
        var out = controller.running();

        assertEquals(1, out.size());
        var a = out.get(0);
        assertEquals("a", a.id());
        assertEquals("A", a.name());
        assertEquals("/media/a/icon.png?v=abc", a.iconPath());
        assertEquals("/media/a/cover-1.png?v=def", a.cover());
        assertEquals("RUNNING", a.state());
        assertTrue(a.streamReady());
        // 没有传 ViewLeaseService 时按「没人看」处理
        assertFalse(a.viewing());
    }

    @Test
    void emptyWhenNothingRunning() {
        GameRepository repo = mock(GameRepository.class);
        SessionService sessions = mock(SessionService.class);
        when(repo.findAllByOrderByNameAsc()).thenReturn(List.of(game("a")));
        when(sessions.statuses(anyList())).thenReturn(Map.of(
                "a", new SessionService.SessionStatus("a", SessionService.State.FAILED,
                        "failed", null, true)));

        var view = sessionView(false);
        var controller = new RunningSessionsController(repo, sessions, view);
        assertTrue(controller.running().isEmpty());
        // 没有运行中的条目就不该去探端口 / 窗口
        verifyNoInteractions(view);
    }

    @Test
    void missingStatusIsSkipped() {
        GameRepository repo = mock(GameRepository.class);
        SessionService sessions = mock(SessionService.class);
        when(repo.findAllByOrderByNameAsc()).thenReturn(List.of(game("a")));
        when(sessions.statuses(anyList())).thenReturn(Map.of());

        var controller = new RunningSessionsController(repo, sessions, sessionView(false));
        assertTrue(controller.running().isEmpty());
    }

    @Test
    void noGamesNeverQueriesSessions() {
        GameRepository repo = mock(GameRepository.class);
        SessionService sessions = mock(SessionService.class);
        when(repo.findAllByOrderByNameAsc()).thenReturn(List.of());

        var controller = new RunningSessionsController(repo, sessions, sessionView(false));
        assertTrue(controller.running().isEmpty());
        verifyNoInteractions(sessions);
    }
}
