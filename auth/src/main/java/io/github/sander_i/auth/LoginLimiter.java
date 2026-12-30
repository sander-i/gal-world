// SPDX-License-Identifier: MIT
package io.github.sander_i.auth;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

final class LoginLimiter {
    private record Failure(int count, long until) {}
    private final Map<String, Failure> failures = new LinkedHashMap<>(128, .75f, true);
    private final Clock clock;
    LoginLimiter(Clock clock) { this.clock = clock; }

    static String key(String username, String ip) {
        return ip + "/" + username.toLowerCase(Locale.ROOT);
    }

    synchronized boolean blocked(String key) {
        Failure failure = failures.get(key);
        return failure != null && failure.until > clock.millis();
    }

    synchronized void fail(String key) {
        long now = clock.millis();
        Failure previous = failures.get(key);
        int n = previous == null || now - previous.until > 900_000 ? 1 : Math.min(10, previous.count + 1);
        long wait = n < 5 ? 0 : Math.min(900_000, 30_000L << (n - 5));
        failures.put(key, new Failure(n, now + wait));
        if (failures.size() > 10_000) failures.remove(failures.keySet().iterator().next());
    }

    synchronized void clear(String key) { failures.remove(key); }
}
