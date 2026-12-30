/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 sander
 */

package io.github.sander_i.web;

import io.github.sander_i.config.PathConfig;
import io.github.sander_i.repo.GameRepository;
import io.github.sander_i.service.ViewLeaseService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 租约接口契约：200 + Cookie、409 + holder=other、404、204 */
class ViewLeaseControllerTest {

    GameRepository games;
    ViewLeaseService leases;
    ViewLeaseController controller;

    @BeforeEach
    void setUp() {
        games = mock(GameRepository.class);
        leases = new ViewLeaseService();
        controller = new ViewLeaseController(leases, games);
        when(games.existsById("demo")).thenReturn(true);
    }

    private MockHttpServletResponse res() {
        return new MockHttpServletResponse();
    }

    @Test
    void 申请成功下发Cookie且响应体不含token() {
        MockHttpServletResponse res = res();
        ResponseEntity<?> out = controller.acquire("demo", new ViewLeaseController.LeaseRequest("c1"), res);

        assertEquals(200, out.getStatusCode().value());
        var body = (ViewLeaseController.LeaseResponse) out.getBody();
        assertNotNull(body);
        assertTrue(body.ok());
        assertTrue(body.expiresAt() > System.currentTimeMillis() - 1000);

        String cookie = res.getHeader(HttpHeaders.SET_COOKIE);
        assertNotNull(cookie);
        assertTrue(cookie.startsWith(ViewLeaseService.COOKIE + "="), cookie);
        assertTrue(cookie.contains("Path=/stream/demo/"), cookie);
        assertTrue(cookie.contains("HttpOnly"), cookie);
        assertTrue(cookie.contains("SameSite=Lax"), cookie);

        String token = ViewLeaseService.tokenFromCookieHeader(cookie.split(";")[0]);
        assertTrue(leases.valid("demo", token));
        // token 只能走 Cookie：响应体里出现就是泄漏
        assertFalse(out.getBody().toString().contains(token));
    }

    @Test
    void 刷新同一客户端返回同一token() {
        MockHttpServletResponse first = res();
        controller.acquire("demo", new ViewLeaseController.LeaseRequest("c1"), first);
        MockHttpServletResponse second = res();
        ResponseEntity<?> out = controller.refresh("demo", new ViewLeaseController.LeaseRequest("c1"), second);

        assertEquals(200, out.getStatusCode().value());
        String a = ViewLeaseService.tokenFromCookieHeader(first.getHeader(HttpHeaders.SET_COOKIE).split(";")[0]);
        String b = ViewLeaseService.tokenFromCookieHeader(second.getHeader(HttpHeaders.SET_COOKIE).split(";")[0]);
        assertEquals(a, b);
    }

    @Test
    void 第二台设备冲突返回409() {
        controller.acquire("demo", new ViewLeaseController.LeaseRequest("c1"), res());

        var e = assertThrows(ViewLeaseService.ConflictException.class,
                () -> controller.refresh("demo", new ViewLeaseController.LeaseRequest("c2"), res()));
        ResponseEntity<Map<String, Object>> out = controller.conflict(e);

        assertEquals(409, out.getStatusCode().value());
        assertEquals(false, out.getBody().get("ok"));
        assertEquals("other", out.getBody().get("holder"));
    }

    @Test
    void 游戏不存在返回404() {
        ResponseEntity<?> out = controller.acquire("missing", new ViewLeaseController.LeaseRequest("c1"), res());
        assertEquals(404, out.getStatusCode().value());
    }

    @Test
    void 释放返回204且租约立即失效() {
        controller.acquire("demo", new ViewLeaseController.LeaseRequest("c1"), res());
        String token = leases.peek("demo").token();

        ResponseEntity<Void> out = controller.release("demo", new ViewLeaseController.LeaseRequest("c1"));

        assertEquals(204, out.getStatusCode().value());
        assertFalse(leases.valid("demo", token));
    }

    @Test
    void 非持有者释放不影响当前观看() {
        controller.acquire("demo", new ViewLeaseController.LeaseRequest("c1"), res());
        String token = leases.peek("demo").token();

        controller.release("demo", new ViewLeaseController.LeaseRequest("c2"));

        assertTrue(leases.valid("demo", token));
    }

    @Test
    void 缺少clientId返回400() {
        var e = assertThrows(IllegalArgumentException.class,
                () -> controller.acquire("demo", new ViewLeaseController.LeaseRequest(null), res()));
        ResponseEntity<Map<String, Object>> out = controller.badRequest(e);
        assertEquals(400, out.getStatusCode().value());
        assertEquals(false, out.getBody().get("ok"));
    }

    // ---------- 串流层：HTTP 代理与 WebSocket 握手都要认同一份租约 ----------

    @Test
    void 代理无Cookie返回403而不是404() throws Exception {
        var proxy = new StreamProxyController(games, new PathConfig(System.getProperty("java.io.tmpdir")),
                leases, true);
        var req = new MockHttpServletRequest("GET", "/stream/demo/");
        assertEquals(403, proxy.proxy("demo", req).getStatusCode().value(),
                "租约失败必须 403：404 会被前端当成会话已停而无限重连");
    }

    @Test
    void 代理Cookie有效时放行到后续逻辑() throws Exception {
        var lease = leases.acquire("demo", "c1");
        var proxy = new StreamProxyController(games, new PathConfig(System.getProperty("java.io.tmpdir")),
                leases, true);
        var req = new MockHttpServletRequest("GET", "/stream/demo/");
        req.addHeader("Cookie", "other=1; " + ViewLeaseService.COOKIE + "=" + lease.token());
        // demo 的端口不在 Selkies 区间，校验通过后按「没在跑」返回 404
        assertEquals(404, proxy.proxy("demo", req).getStatusCode().value());
    }

    @Test
    void 代理关闭开关时不校验Cookie() throws Exception {
        var proxy = new StreamProxyController(games, new PathConfig(System.getProperty("java.io.tmpdir")),
                leases, false);
        var req = new MockHttpServletRequest("GET", "/stream/demo/");
        assertEquals(404, proxy.proxy("demo", req).getStatusCode().value(),
                "开关关闭时行为与引入租约之前一致");
    }

    @Test
    void 代理过期租约返回403() throws Exception {
        var clock = new TestClock();
        var svc = new ViewLeaseService(clock);
        var lease = svc.acquire("demo", "c1");
        clock.advance(ViewLeaseService.TTL.plusSeconds(1));
        var proxy = new StreamProxyController(games, new PathConfig(System.getProperty("java.io.tmpdir")),
                svc, true);
        var req = new MockHttpServletRequest("GET", "/stream/demo/");
        req.addHeader("Cookie", ViewLeaseService.COOKIE + "=" + lease.token());
        assertEquals(403, proxy.proxy("demo", req).getStatusCode().value());
    }

    @Test
    void WebSocket握手拒绝无效租约() {
        var bridge = new StreamWsBridge();
        bridge.setViewLeases(leases);
        bridge.setLeaseEnforce(true);
        try {
            var configurator = new StreamWsBridge.LeaseConfigurator();
            var config = org.mockito.Mockito.mock(
                    jakarta.websocket.server.ServerEndpointConfig.class);
            var response = org.mockito.Mockito.mock(
                    jakarta.websocket.HandshakeResponse.class);

            var noCookie = handshake("/stream/demo/api/websockets", null);
            assertThrows(SecurityException.class,
                    () -> configurator.modifyHandshake(config, noCookie, response));

            var lease = leases.acquire("demo", "c1");
            var wrongGame = handshake("/stream/demo/api/websockets", "x=" + lease.token());
            assertThrows(SecurityException.class,
                    () -> configurator.modifyHandshake(config, wrongGame, response));

            var good = handshake("/stream/demo/api/websockets",
                    ViewLeaseService.COOKIE + "=" + lease.token());
            assertDoesNotThrow(() -> configurator.modifyHandshake(config, good, response));
        } finally {
            bridge.setViewLeases(null);
            bridge.setLeaseEnforce(true);
        }
    }

    @Test
    void WebSocket握手在开关关闭时不校验() {
        var bridge = new StreamWsBridge();
        bridge.setViewLeases(leases);
        bridge.setLeaseEnforce(false);
        try {
            var configurator = new StreamWsBridge.LeaseConfigurator();
            var config = org.mockito.Mockito.mock(
                    jakarta.websocket.server.ServerEndpointConfig.class);
            var response = org.mockito.Mockito.mock(
                    jakarta.websocket.HandshakeResponse.class);
            var req = handshake("/stream/demo/api/websockets", null);
            assertDoesNotThrow(() -> configurator.modifyHandshake(config, req, response));
        } finally {
            bridge.setViewLeases(null);
            bridge.setLeaseEnforce(true);
        }
    }

    private static jakarta.websocket.server.HandshakeRequest handshake(String path, String cookie) {
        var req = org.mockito.Mockito.mock(jakarta.websocket.server.HandshakeRequest.class);
        when(req.getRequestURI()).thenReturn(java.net.URI.create("ws://localhost" + path));
        when(req.getHeaders()).thenReturn(cookie == null
                ? Map.of()
                : Map.of("Cookie", java.util.List.of(cookie)));
        return req;
    }

    /** 可控时钟：验证过期租约在代理层也失效 */
    static final class TestClock extends java.time.Clock {
        private java.time.Instant now = java.time.Instant.parse("2026-01-01T00:00:00Z");

        @Override
        public java.time.ZoneId getZone() {
            return java.time.ZoneOffset.UTC;
        }

        @Override
        public java.time.Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public java.time.Instant instant() {
            return now;
        }

        void advance(java.time.Duration d) {
            now = now.plus(d);
        }
    }
}
