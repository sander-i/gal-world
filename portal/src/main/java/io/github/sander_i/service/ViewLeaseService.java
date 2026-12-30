/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 sander
 */

package io.github.sander_i.service;

import io.github.sander_i.i18n.I18n;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 观看租约：同一游戏同一时刻只允许一台设备看串流。
 *
 * 状态只放内存：门户重启后租约全空，所有设备重新申请即可。做成持久化反而危险——
 * 重启后一个已经关掉的浏览器会「占着」游戏 90 秒，而它根本不会再来续期。
 *
 * 只有租约还不够：PlayView 里拦得住，直接打开 /stream/&lt;id&gt;/ 就绕过了。
 * 所以租约同时签发一个 Cookie，由 {@code StreamProxyController} 与
 * {@code StreamWsBridge} 在代理层再校验一次。
 */
@Service
public class ViewLeaseService {

    private static final Logger log = LoggerFactory.getLogger(ViewLeaseService.class);

    /** 串流 Cookie 名；路径限定在 /stream/&lt;gameId&gt;/，不随其它请求发送 */
    public static final String COOKIE = "moeshelf_view";

    /**
     * 90 秒：前端心跳约 30 秒一次，留三次失败重试的余量。
     * 太短会在手机切后台、短暂丢包时被别的设备抢走；太长则页面崩溃后要等很久才能重新进入。
     */
    public static final Duration TTL = Duration.ofSeconds(90);

    /** 256 位随机串，Cookie 无法被猜中 */
    private static final int TOKEN_BYTES = 32;

    private final Map<String, Lease> leases = new ConcurrentHashMap<>();
    /**
     * 每个游戏签发过的最大 epoch，独立于租约存活。
     *
     * 租约删除后若从 1 重新计数，客户端就无法靠 epoch 区分「释放后重新进入」和
     * 「上一次的旧连接」——已经建立的 WebSocket 拿旧 epoch 也能对上新租约。
     * 条目数与游戏数同量级，不随重启累积。
     */
    private final Map<String, Long> epochs = new ConcurrentHashMap<>();
    /** 租约被新客户端接管（epoch 递增）时的回调；用于断开旧设备的串流连接 */
    private final java.util.List<java.util.function.Consumer<Lease>> takeoverListeners =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    /**
     * 租约过期回收时的回调（按 gameId）。
     *
     * WebSocket 只在握手时校验一次，过期后连接本身不会自己断——设备切后台、
     * 崩溃或被强杀时，旧连接会一直收流。sweep 回收条目时通知一次，由
     * StreamWsBridge 断开该游戏的所有浏览器连接（MOBILE-PLAN §5.3）。
     */
    private final java.util.List<java.util.function.Consumer<String>> expireListeners =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    private final SecureRandom random = new SecureRandom();
    private final Clock clock;

    public ViewLeaseService() {
        this(Clock.systemUTC());
    }

    /** 测试用可控时钟 */
    public ViewLeaseService(Clock clock) {
        this.clock = clock;
    }

    public record Lease(String gameId, String clientId, String token, long expiresAt, long epoch) {
    }

    /** 租约被别的客户端占着；由控制器映射成 409 + holder=other */
    public static class ConflictException extends RuntimeException {
        public ConflictException(String message) {
            super(message);
        }
    }

    /**
     * 申请或续期。
     *
     * 同一 clientId 走续期分支，**不换 token、不动 epoch**：token 与 Cookie、
     * 已建立的 WebSocket 绑定，心跳每 30 秒换一次的话，正在传的 HTTP 请求会
     * 拿旧 Cookie 撞上 403，串流会周期性断一下。换 token 的安全收益为零——
     * 旧 token 只属于同一个 clientId，续期本来就不该影响它。
     *
     * 只有「换人」才递增 epoch 并重签 token：过期后被接管、或显式释放后再进入。
     */
    public Lease acquire(String gameId, String clientId) {
        if (gameId == null || gameId.isBlank()) {
            throw new IllegalArgumentException(I18n.t("没有这个游戏"));
        }
        if (clientId == null || clientId.isBlank()) {
            throw new IllegalArgumentException(I18n.t("缺少 clientId"));
        }
        long now = clock.millis();
        // 是否换人（epoch 递增）。数组是为了在 compute 的 lambda 里写、在锁外读：
        // 回调要关闭旧 WebSocket，不能握着 ConcurrentHashMap 的分段锁去做。
        boolean[] tookOver = {false};
        Lease lease = leases.compute(gameId, (id, cur) -> {
            if (cur != null && cur.expiresAt() > now) {
                if (!cur.clientId().equals(clientId)) {
                    throw new ConflictException(I18n.t("其他设备正在观看这个游戏"));
                }
                // 续期不换 token、不动 epoch，见方法注释
                return new Lease(id, clientId, cur.token(), now + TTL.toMillis(), cur.epoch());
            }
            // 只有真的换人/过期接管才占新号，冲突分支不会走到这里。
            // 首次签发（此前从没发过这个游戏的租约）不算接管——没有旧连接需要断开。
            tookOver[0] = cur != null || epochs.containsKey(id);
            long epoch = epochs.merge(id, 1L, (prev, one) -> prev + 1);
            return new Lease(id, clientId, newToken(), now + TTL.toMillis(), epoch);
        });
        if (tookOver[0]) {
            notifyTakeover(lease);
        }
        log.debug("观看租约 {} 签发给 {}，epoch={}", gameId, clientId, lease.epoch());
        return lease;
    }

    /**
     * 注册「换人」回调：新客户端接管同一游戏时触发。
     *
     * 只靠 Cookie 校验拦不住已经建立的 WebSocket——握手通过后画面会一直流，
     * 旧设备即使再续不上租约也不会自己断开。代理层在每次 HTTP 请求上重新校验，
     * 但 WS 只握手一次，所以必须由这里主动通知断开。
     */
    public void onTakeover(java.util.function.Consumer<Lease> listener) {
        if (listener != null) {
            takeoverListeners.add(listener);
        }
    }

    /** 注册「过期回收」回调；sweep 清掉某游戏的租约时触发一次 */
    public void onExpire(java.util.function.Consumer<String> listener) {
        if (listener != null) {
            expireListeners.add(listener);
        }
    }

    private void notifyTakeover(Lease lease) {
        for (var l : takeoverListeners) {
            try {
                l.accept(lease);
            } catch (RuntimeException e) {
                // 一个监听器失败不能影响租约签发本身
                log.warn("观看租约接管回调失败 {}: {}", lease.gameId(), e.toString());
            }
        }
    }

    /** 游戏停止、会话结束时强制清掉，不看持有者是谁 */
    public void release(String gameId) {
        if (gameId == null || gameId.isBlank()) {
            return;
        }
        if (leases.remove(gameId) != null) {
            log.debug("观看租约已释放 {}", gameId);
            notifyExpired(gameId);
        }
    }

    /**
     * 客户端主动释放（离开游玩页 / 关标签）。
     *
     * 只有持有者能删：否则任何设备发一个 DELETE 就能把正在观看的那台踢下线，
     * 等于绕过了「禁止第二路观看」。不匹配时静默忽略，不告诉调用方当前持有者是谁。
     */
    public void release(String gameId, String clientId) {
        if (gameId == null || gameId.isBlank() || clientId == null) {
            return;
        }
        leases.computeIfPresent(gameId, (id, cur) -> cur.clientId().equals(clientId) ? null : cur);
    }

    /** 代理层校验：无 token、过期、不匹配都算无效 */
    public boolean valid(String gameId, String token) {
        if (gameId == null || gameId.isBlank() || token == null || token.isEmpty()) {
            return false;
        }
        Lease cur = leases.get(gameId);
        if (cur == null || cur.expiresAt() <= clock.millis()) {
            return false;
        }
        return MessageDigest.isEqual(
                cur.token().getBytes(StandardCharsets.UTF_8),
                token.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 是否有设备正在观看（运行中列表用来显示「其他设备观看中」）。
     *
     * 名字与 {@code RunningSessionsController} 的调用点一致；返回布尔而不是租约本身，
     * 避免把 token 带出本类。
     */
    public boolean viewing(String gameId) {
        Lease cur = gameId == null ? null : leases.get(gameId);
        return cur != null && cur.expiresAt() > clock.millis();
    }

    /** 当前租约快照；WS 握手用它取 epoch，测试与诊断也用，不含判断逻辑 */
    public Lease peek(String gameId) {
        return leases.get(gameId);
    }

    /**
     * 清理过期条目。
     *
     * 过期本身在 {@link #acquire} / {@link #valid} 里按时间判断，这里只是回收内存，
     * 所以晚几十秒清掉不影响正确性。
     */
    @Scheduled(fixedDelay = 30_000, initialDelay = 30_000)
    public void sweep() {
        long now = clock.millis();
        java.util.List<String> expired = new java.util.ArrayList<>();
        leases.entrySet().removeIf(e -> {
            if (e.getValue().expiresAt() <= now) {
                expired.add(e.getKey());
                return true;
            }
            return false;
        });
        // 回调放到锁外：监听器要关闭 WebSocket，不能在遍历 ConcurrentHashMap 时做
        for (String gameId : expired) {
            notifyExpired(gameId);
        }
    }

    private void notifyExpired(String gameId) {
        for (var l : expireListeners) {
            try {
                l.accept(gameId);
            } catch (RuntimeException e) {
                log.warn("观看租约过期回调失败 {}: {}", gameId, e.toString());
            }
        }
    }

    /** Cookie 路径：只覆盖该游戏的串流请求，门户其它接口收不到它 */
    public static String cookiePath(String gameId) {
        return "/stream/" + gameId + "/";
    }

    /**
     * 从 Cookie 头里取租约 token。
     *
     * HTTP 代理与 WebSocket 握手两条路径都要解析，握手拿到的只有原始头，
     * 所以统一按字符串解析而不是走 Servlet API。
     */
    public static String tokenFromCookieHeader(String header) {
        if (header == null || header.isEmpty()) {
            return null;
        }
        for (String part : header.split(";")) {
            int eq = part.indexOf('=');
            if (eq < 0) {
                continue;
            }
            String cookieName = part.substring(0, eq).trim();
            if (cookieName.equals(COOKIE) || cookieName.equals("galworld_view")) {
                String v = part.substring(eq + 1).trim();
                // 允许浏览器给值加引号
                if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
                    v = v.substring(1, v.length() - 1);
                }
                return v.isEmpty() ? null : v;
            }
        }
        return null;
    }

    private String newToken() {
        byte[] b = new byte[TOKEN_BYTES];
        random.nextBytes(b);
        return HexFormat.of().formatHex(b);
    }
}
