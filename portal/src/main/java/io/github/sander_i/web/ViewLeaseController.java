/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 sander
 */

package io.github.sander_i.web;

import io.github.sander_i.repo.GameRepository;
import io.github.sander_i.service.ViewLeaseService;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 观看租约接口。
 *
 * 响应体里**不放 token**：token 只通过 HttpOnly Cookie 下发，这样页面脚本
 * 读不到它，也就不会被误打进日志、埋点或错误上报。
 *
 * 路径与响应契约由前端约定（docs/MOBILE-PLAN.md §5.2），改动前先对齐前端。
 * expiresAt 用 epoch 毫秒（与 JS 的 Date.now() 同一刻度，前端不用再解析字符串）。
 */
@RestController
@RequestMapping("/api/games")
public class ViewLeaseController {

    private final ViewLeaseService leases;
    private final GameRepository games;

    public ViewLeaseController(ViewLeaseService leases, GameRepository games) {
        this.leases = leases;
        this.games = games;
    }

    public record LeaseRequest(String clientId) {
    }

    public record LeaseResponse(boolean ok, long expiresAt) {
    }

    @PostMapping("/{id}/view/lease")
    public ResponseEntity<?> acquire(@PathVariable String id,
                                     @RequestBody(required = false) LeaseRequest body,
                                     HttpServletResponse res) {
        if (!games.existsById(id)) {
            return ResponseEntity.notFound().build();
        }
        return issue(id, body, res);
    }

    /** 心跳续期；与首次申请走同一套逻辑，但不会换 token（见 ViewLeaseService#acquire） */
    @PostMapping("/{id}/view/lease/refresh")
    public ResponseEntity<?> refresh(@PathVariable String id,
                                     @RequestBody(required = false) LeaseRequest body,
                                     HttpServletResponse res) {
        if (!games.existsById(id)) {
            return ResponseEntity.notFound().build();
        }
        return issue(id, body, res);
    }

    @DeleteMapping("/{id}/view/lease")
    public ResponseEntity<Void> release(@PathVariable String id,
                                        @RequestBody(required = false) LeaseRequest body) {
        if (!games.existsById(id)) {
            // 游戏已删：顺手清掉残留租约，但按契约仍回 404
            leases.release(id);
            return ResponseEntity.notFound().build();
        }
        leases.release(id, body == null ? null : body.clientId());
        return ResponseEntity.noContent().build();
    }

    private ResponseEntity<?> issue(String id, LeaseRequest body, HttpServletResponse res) {
        var lease = leases.acquire(id, body == null ? null : body.clientId());
        // 每次签发都重下 Cookie：续期时 token 不变，重复下发是幂等的；
        // 被接管后的新 token 也靠这里覆盖旧值。
        ResponseCookie cookie = ResponseCookie.from(ViewLeaseService.COOKIE, lease.token())
                .path(ViewLeaseService.cookiePath(id))
                .maxAge(ViewLeaseService.TTL)
                .httpOnly(true)
                // Lax 而不是 Strict：从门户其它页面点进游玩页是站内跳转，两者都带；
                // Lax 还能兼容用户直接在地址栏打开串流页。
                .sameSite("Lax")
                .build();
        res.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
        return ResponseEntity.ok(new LeaseResponse(true, lease.expiresAt()));
    }

    /** 被别的设备占着：409 + holder=other，前端据此显示「其他设备观看中」 */
    @ExceptionHandler(ViewLeaseService.ConflictException.class)
    public ResponseEntity<Map<String, Object>> conflict(ViewLeaseService.ConflictException e) {
        return ResponseEntity.status(409).body(Map.of("ok", false, "holder", "other"));
    }

    /** 缺 clientId 等参数错误；文案走语言包，与其它控制器的错误体一致 */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> badRequest(IllegalArgumentException e) {
        return ResponseEntity.badRequest()
                .body(Map.of("ok", false, "message", String.valueOf(e.getMessage())));
    }
}
