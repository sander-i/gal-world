// SPDX-License-Identifier: MIT
package io.github.sander_i.auth;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import static java.nio.charset.StandardCharsets.UTF_8;
import static io.github.sander_i.auth.SessionTokens.*;

@Service
@Transactional
class Accounts {
    record User(String id, String username, String role, boolean enabled, long createdAt, Long lastLogin,
                boolean initialAdmin) {}
    record Input(String username, String password, String role, Boolean enabled, boolean remember, String ip) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Login(User user, String accessToken, long accessExpiresAt, String rememberToken, Long rememberExpiresAt) {}

    static class Failure extends RuntimeException {
        final int status;
        final String code;
        Failure(int status, String code) { this.status = status; this.code = code; }
    }

    private final JdbcTemplate db;
    private final SessionTokens tokens;
    private final BCryptPasswordEncoder bcrypt = new BCryptPasswordEncoder(10);
    private final String dummy = bcrypt.encode(random());
    private final LoginLimiter limiter = new LoginLimiter(Clock.systemUTC());

    Accounts(JdbcTemplate db, SessionTokens tokens) {
        this.db = db;
        this.tokens = tokens;
    }

    int count() {
        return db.queryForObject("SELECT COUNT(*) FROM accounts", Integer.class);
    }

    // Serialize bootstrap and last-admin decisions across transactions, including an empty user table.
    private void lock() {
        db.queryForObject("SELECT id FROM account_lock WHERE id=1 FOR UPDATE", Integer.class);
    }

    private void admin(String actor) {
        if ("deploy".equals(actor)) return;
        if (db.queryForObject("""
                SELECT COUNT(*) FROM accounts a JOIN login_sessions s ON s.account_id=a.id
                WHERE s.sid=? AND s.key_id=? AND s.expires_at>? AND a.enabled AND a.account_role='ADMIN'
                """, Integer.class, actor, tokens.keyId, now()) != 1) throw new Failure(403, "ADMIN");
    }

    List<User> users(String actor) {
        admin(actor);
        return select("ORDER BY created_at");
    }

    private List<User> select(String clause, Object... params) {
        return db.query("SELECT id,username,account_role,enabled,created_at,last_login,initial_admin FROM accounts " + clause,
                (rs, row) -> new User(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getBoolean(4), rs.getLong(5), rs.getObject(6, Long.class), rs.getBoolean(7)), params);
    }

    private User find(String id) {
        return select("WHERE id=?", id).stream().findFirst().orElseThrow(() -> new Failure(404, "MISSING"));
    }

    private static long now() { return Instant.now().getEpochSecond(); }
    private static String role(String role) {
        if (!"ADMIN".equals(role) && !"USER".equals(role)) throw new Failure(400, "ROLE");
        return role;
    }

    private static boolean valid(String password) {
        return password != null && password.length() <= 72 && password.codePointCount(0, password.length()) >= 8
                && password.getBytes(UTF_8).length <= 72 && password.indexOf(0) < 0;
    }

    private String hash(String password) {
        if (!valid(password)) throw new Failure(400, "PASSWORD");
        return bcrypt.encode(password);
    }

    User create(String actor, Input input, boolean bootstrap) {
        lock();
        if (bootstrap) {
            if (count() > 0) throw new Failure(409, "INITIALIZED");
        } else {
            admin(actor);
            if (count() == 0) throw new Failure(409, "BOOTSTRAP");
        }
        String name = input.username;
        if (name == null || !name.matches("[a-zA-Z0-9_-]{3,32}")) throw new Failure(400, "USERNAME");
        if (!select("WHERE username=?", name).isEmpty()) throw new Failure(409, "DUPLICATE");
        String id = userId();
        db.update("INSERT INTO accounts(id,username,password_hash,account_role,created_at,initial_admin) VALUES(?,?,?,?,?,?)",
                id, name, hash(input.password), bootstrap ? "ADMIN" : role(input.role), now(), bootstrap);
        return find(id);
    }

    User change(String actor, String id, Input input) {
        lock();
        admin(actor);
        User old = find(id);
        if (old.initialAdmin && (input == null || Boolean.FALSE.equals(input.enabled))) {
            throw new Failure(409, "INITIAL_ADMIN");
        }
        if (input == null) {
            db.update("DELETE FROM accounts WHERE id=?", id);
        } else {
            if (input.username != null) throw new Failure(400, "USERNAME");
            db.update("UPDATE accounts SET enabled=?, account_role=? WHERE id=?",
                    input.enabled == null ? old.enabled : input.enabled,
                    input.role == null ? old.role : role(input.role), id);
            if (input.password != null) db.update("UPDATE accounts SET password_hash=? WHERE id=?", hash(input.password), id);
            db.update("DELETE FROM login_sessions WHERE account_id=?", id);
        }
        if (db.queryForObject("SELECT COUNT(*) FROM accounts WHERE enabled AND account_role='ADMIN'", Integer.class) == 0) {
            throw new Failure(409, "LAST_ADMIN");
        }
        return input == null ? old : find(id);
    }

    Login login(Input input) {
        String name = input.username;
        if (name == null || !name.matches("[a-zA-Z0-9_-]{3,32}")) throw new Failure(401, "LOGIN");
        String key = LoginLimiter.key(name, input.ip);
        if (limiter.blocked(key)) throw new Failure(429, "LOGIN");
        var hashes = db.queryForList("SELECT password_hash FROM accounts WHERE username=?", String.class, name);
        boolean matches = bcrypt.matches(valid(input.password) ? input.password : "", hashes.isEmpty() ? dummy : hashes.get(0));
        lock();
        var users = select("WHERE username=? AND enabled AND password_hash=?", name, hashes.isEmpty() ? dummy : hashes.get(0));
        if (!matches || users.isEmpty()) {
            limiter.fail(key);
            throw new Failure(401, "LOGIN");
        }
        limiter.clear(key);
        String id = users.get(0).id;
        db.update("UPDATE accounts SET last_login=? WHERE id=?", now(), id);
        return issue(random(), find(id), input.remember);
    }

    private Login issue(String sid, User user, boolean remember) {
        long issued = now(), expires = issued + 7200;
        Long until = remember ? issued + 30L * 86400 : null;
        db.update("MERGE INTO login_sessions(sid,account_id,expires_at,key_id) KEY(sid) VALUES(?,?,?,?)",
                sid, user.id, remember ? until : expires, tokens.keyId);
        String token = remember ? random() : null;
        if (remember) db.update("INSERT INTO remember_tokens(digest,sid) VALUES(?,?)", digest(token), sid);
        return new Login(user, tokens.sign(sid, user, issued, expires), expires, token, until);
    }

    // A replay must commit the family deletion even though the request returns 401.
    @Transactional(noRollbackFor = Failure.class)
    Login refresh(String token) {
        if (token == null) throw new Failure(401, "SESSION");
        lock();
        String hash = digest(token);
        var sessions = db.query("""
                SELECT s.sid,s.account_id,t.consumed FROM login_sessions s JOIN remember_tokens t ON t.sid=s.sid
                WHERE t.digest=? AND s.key_id=? AND s.expires_at>?
                """, (rs, row) -> new Family(rs.getString(1), rs.getString(2), rs.getBoolean(3)), hash, tokens.keyId, now());
        if (sessions.isEmpty()) throw new Failure(401, "SESSION");
        var family = sessions.get(0);
        if (family.consumed) {
            db.update("DELETE FROM login_sessions WHERE sid=?", family.sid);
            throw new Failure(401, "SESSION");
        }
        db.update("UPDATE remember_tokens SET consumed=TRUE WHERE digest=?", hash);
        return issue(family.sid, find(family.id), true);
    }
    private record Family(String sid, String id, boolean consumed) {}

    void logout(String sid, String token) {
        lock();
        if (token != null) db.update("DELETE FROM login_sessions WHERE sid IN (SELECT sid FROM remember_tokens WHERE digest=?)", digest(token));
        if (sid != null) db.update("DELETE FROM login_sessions WHERE sid=?", sid);
    }

    void revokeAll() {
        lock();
        db.update("DELETE FROM login_sessions");
    }

    Set<String> active() {
        db.update("DELETE FROM login_sessions WHERE expires_at<=? OR key_id<>?", now(), tokens.keyId);
        return Set.copyOf(db.queryForList("SELECT sid FROM login_sessions", String.class));
    }
}
