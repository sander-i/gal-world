// SPDX-License-Identifier: MIT
package io.github.sander_i.auth;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.*;
import static io.github.sander_i.auth.Accounts.*;

@RestController
@RequestMapping("/internal")
class InternalController {
    private final Accounts accounts;
    private final ConfigurableApplicationContext context;
    private final String version;
    private static final String ACTOR = "X-MoeShelf-Actor";

    InternalController(Accounts accounts, ConfigurableApplicationContext context,
                       @Value("${moeshelf.auth.version}") String version) {
        this.accounts = accounts;
        this.context = context;
        this.version = version;
    }

    @GetMapping("/health")
    Map<String, Object> health() {
        int count = accounts.count();
        return Map.of("ok", true, "version", version, "userCount", count, "needsBootstrap", count == 0);
    }

    @PostMapping("/shutdown")
    void shutdown() {
        new Thread(context::close, "auth-shutdown").start();
    }

    @RequestMapping(path="/config", method={RequestMethod.GET, RequestMethod.PUT})
    Map<String, Boolean> config() { return Map.of("allowAdminCreate", true); }

    @PostMapping("/bootstrap")
    User bootstrap(@RequestBody Input input) { return accounts.create(null, input, true); }

    @PostMapping("/login")
    Login login(@RequestBody Input input) { return accounts.login(input); }

    record Session(String rememberToken, String sid) {}
    @PostMapping("/refresh")
    Login refresh(@RequestBody Session session) { return accounts.refresh(session.rememberToken); }

    @PostMapping("/logout")
    void logout(@RequestBody Session session) { accounts.logout(session.sid, session.rememberToken); }

    @PostMapping("/revoke-all")
    void revoke() { accounts.revokeAll(); }

    @GetMapping("/sessions")
    Set<String> sessions() { return accounts.active(); }

    @GetMapping("/users")
    List<User> users(@RequestHeader(ACTOR) String actor) { return accounts.users(actor); }

    @PostMapping("/users")
    User create(@RequestHeader(ACTOR) String actor, @RequestBody Input input) {
        return accounts.create(actor, input, false);
    }

    @PatchMapping("/users/{id}")
    User update(@RequestHeader(ACTOR) String actor, @PathVariable String id, @RequestBody Input input) {
        return accounts.change(actor, id, input);
    }

    @DeleteMapping("/users/{id}")
    User remove(@RequestHeader(ACTOR) String actor, @PathVariable String id) {
        return accounts.change(actor, id, null);
    }

    @ExceptionHandler(Failure.class)
    ResponseEntity<?> failed(Failure failure) {
        return ResponseEntity.status(failure.status).body(Map.of("code", failure.code));
    }
}
