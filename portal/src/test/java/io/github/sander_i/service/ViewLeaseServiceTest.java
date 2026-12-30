/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 sander
 */

package io.github.sander_i.service;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** 观看租约：同一游戏同一时刻只允许一台设备观看 */
class ViewLeaseServiceTest {

    /** 可拨动的时钟，让 TTL 与清理逻辑能在毫秒级验证 */
    static final class MovableClock extends Clock {
        private Instant now = Instant.parse("2026-01-01T00:00:00Z");

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }

        void advance(Duration d) {
            now = now.plus(d);
        }
    }

    private MovableClock clock;
    private ViewLeaseService service;

    private void fresh() {
        clock = new MovableClock();
        service = new ViewLeaseService(clock);
    }

    @Test
    void 首次申请签发新租约() {
        fresh();
        var lease = service.acquire("g1", "c1");

        assertEquals("g1", lease.gameId());
        assertEquals("c1", lease.clientId());
        assertEquals(1, lease.epoch());
        assertEquals(32 * 2, lease.token().length(), "32 字节十六进制");
        assertTrue(service.valid("g1", lease.token()));
        assertEquals(clock.millis() + ViewLeaseService.TTL.toMillis(), lease.expiresAt());
    }

    @Test
    void 同一客户端续期保持token与epoch() {
        fresh();
        var first = service.acquire("g1", "c1");
        clock.advance(Duration.ofSeconds(60));
        var second = service.acquire("g1", "c1");

        assertEquals(first.token(), second.token(), "续期不换 token，否则在途请求会 403");
        assertEquals(first.epoch(), second.epoch());
        assertTrue(second.expiresAt() > first.expiresAt(), "过期时间要往后推");
    }

    @Test
    void 不同客户端未过期时冲突() {
        fresh();
        service.acquire("g1", "c1");
        assertThrows(ViewLeaseService.ConflictException.class,
                () -> service.acquire("g1", "c2"));
        assertTrue(service.valid("g1", service.peek("g1").token()), "冲突不能影响原持有者");
    }

    @Test
    void 过期后任何人都能接管且换token递增epoch() {
        fresh();
        var first = service.acquire("g1", "c1");
        clock.advance(ViewLeaseService.TTL.plusSeconds(1));

        var second = service.acquire("g1", "c2");

        assertEquals("c2", second.clientId());
        assertEquals(2, second.epoch());
        assertNotEquals(first.token(), second.token());
        assertFalse(service.valid("g1", first.token()), "旧 token 立即失效");
        assertTrue(service.valid("g1", second.token()));
    }

    @Test
    void 过期后原客户端也能重新拿到() {
        fresh();
        var first = service.acquire("g1", "c1");
        clock.advance(ViewLeaseService.TTL.plusSeconds(1));
        var again = service.acquire("g1", "c1");

        assertEquals(2, again.epoch());
        assertNotEquals(first.token(), again.token());
    }

    @Test
    void 显式释放后别的客户端可立即进入() {
        fresh();
        service.acquire("g1", "c1");
        service.release("g1");
        assertFalse(service.viewing("g1"));

        var second = service.acquire("g1", "c2");
        assertEquals("c2", second.clientId());
        assertEquals(2, second.epoch());
    }

    @Test
    void 只有持有者能删除租约() {
        fresh();
        var held = service.acquire("g1", "c1");

        service.release("g1", "c2");
        assertTrue(service.valid("g1", held.token()), "非持有者的 DELETE 不能踢掉正在观看的设备");

        service.release("g1", "c1");
        assertFalse(service.valid("g1", held.token()));
    }

    @Test
    void 无效token一律拒绝() {
        fresh();
        service.acquire("g1", "c1");
        assertFalse(service.valid("g1", null));
        assertFalse(service.valid("g1", ""));
        assertFalse(service.valid("g1", "deadbeef"));
        assertFalse(service.valid("g2", service.peek("g1").token()), "token 不能跨游戏复用");
        assertFalse(service.valid(null, "x"));
    }

    @Test
    void 过期租约在校验时立即失效() {
        fresh();
        var lease = service.acquire("g1", "c1");
        clock.advance(ViewLeaseService.TTL);
        assertFalse(service.valid("g1", lease.token()), "到期那一刻就算过期");
        assertFalse(service.viewing("g1"));
    }

    @Test
    void 清理任务回收过期条目() {
        fresh();
        service.acquire("g1", "c1");
        service.acquire("g2", "c1");
        clock.advance(Duration.ofSeconds(60));
        service.acquire("g2", "c1");   // g2 续期，g1 不续
        clock.advance(Duration.ofSeconds(40));  // g1 过期 10 秒，g2 还剩 50 秒

        service.sweep();

        assertNull(service.peek("g1"), "过期条目要回收，避免长期堆积");
        assertNotNull(service.peek("g2"));
    }

    @Test
    void 缺少参数时报错而不是静默签租约() {
        fresh();
        assertThrows(IllegalArgumentException.class, () -> service.acquire("g1", " "));
        assertThrows(IllegalArgumentException.class, () -> service.acquire(" ", "c1"));
        assertThrows(IllegalArgumentException.class, () -> service.acquire(null, "c1"));
    }

    /** 并发抢同一个游戏只能有一个成功，否则两台设备会同时拿到不同 token */
    @Test
    void 并发申请只有一个客户端成功() throws Exception {
        fresh();
        int n = 16;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(n);
        AtomicInteger ok = new AtomicInteger();
        AtomicReference<ViewLeaseService.Lease> winner = new AtomicReference<>();
        for (int i = 0; i < n; i++) {
            String client = "c" + i;
            pool.submit(() -> {
                try {
                    start.await();
                    var lease = service.acquire("g1", client);
                    winner.set(lease);
                    ok.incrementAndGet();
                } catch (ViewLeaseService.ConflictException ignored) {
                    // 预期内
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(5, TimeUnit.SECONDS));
        pool.shutdownNow();

        assertEquals(1, ok.get());
        assertTrue(service.valid("g1", winner.get().token()));
    }

    @Test
    void Cookie解析取moeshelf_view() {
        assertEquals("abc", ViewLeaseService.tokenFromCookieHeader("moeshelf_view=abc"));
        assertEquals("abc", ViewLeaseService.tokenFromCookieHeader("a=1; moeshelf_view=abc; b=2"));
        assertEquals("abc", ViewLeaseService.tokenFromCookieHeader("moeshelf_view=\"abc\""));
        assertNull(ViewLeaseService.tokenFromCookieHeader(null));
        assertNull(ViewLeaseService.tokenFromCookieHeader(""));
        assertNull(ViewLeaseService.tokenFromCookieHeader("other=abc"));
        assertNull(ViewLeaseService.tokenFromCookieHeader("moeshelf_view="));
        // 名字相近的 Cookie 不能误匹配
        assertNull(ViewLeaseService.tokenFromCookieHeader("xmoeshelf_view=abc"));
    }

    @Test
    void Cookie路径限定到该游戏的串流前缀() {
        assertEquals("/stream/g1/", ViewLeaseService.cookiePath("g1"));
    }

    /**
     * 换人时必须通知监听器：已建立的 WebSocket 只在握手时校验过一次 Cookie，
     * 不主动断开的话旧设备会一直收画面，等于两路同时观看。
     */
    @Test
    void 换人时触发接管回调并带上新epoch() {
        fresh();
        AtomicReference<ViewLeaseService.Lease> got = new AtomicReference<>();
        service.onTakeover(got::set);

        service.acquire("g1", "c1");
        assertNull(got.get(), "首次签发不是接管，不该触发");

        // 同一客户端续期也不触发
        clock.advance(Duration.ofSeconds(30));
        service.acquire("g1", "c1");
        assertNull(got.get());

        // 过期后被别人接管才触发
        clock.advance(ViewLeaseService.TTL);
        var second = service.acquire("g1", "c2");
        assertNotNull(got.get());
        assertEquals("g1", got.get().gameId());
        assertEquals(second.epoch(), got.get().epoch());
        assertEquals("c2", got.get().clientId());
    }

    /** 回调抛异常不能影响租约签发本身，否则一个监听器的问题会让串流整体不可用 */
    @Test
    void 接管回调异常不影响签发() {
        fresh();
        service.onTakeover(lease -> {
            throw new IllegalStateException("boom");
        });
        var first = service.acquire("g1", "c1");
        clock.advance(ViewLeaseService.TTL);
        var second = service.acquire("g1", "c2");

        assertEquals(2, second.epoch());
        assertTrue(service.valid("g2", service.acquire("g2", "c1").token()));
        assertFalse(service.valid("g1", first.token()));
    }

    /**
     * 过期回收要通知监听器：WS 只在握手时校验一次，过期后连接不会自己断，
     * 不通知的话切后台/崩溃的设备会一直收流。
     */
    @Test
    void 清理过期租约时触发过期回调() {
        fresh();
        AtomicReference<String> expiredGame = new AtomicReference<>();
        service.onExpire(expiredGame::set);

        service.acquire("g1", "c1");
        service.acquire("g2", "c1");
        clock.advance(Duration.ofSeconds(60));
        service.acquire("g2", "c1");          // g2 续期，g1 不续
        clock.advance(Duration.ofSeconds(40)); // g1 过期 10 秒，g2 还剩 50 秒

        service.sweep();

        assertEquals("g1", expiredGame.get(), "只对真正过期的那条触发");
        assertNotNull(service.peek("g2"), "g2 未过期");
    }
}
